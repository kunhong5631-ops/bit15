package com.service;

import com.model.kalshi.CreateOrderResponse;
import com.model.kalshi.GetEventResponse;
import com.model.kalshi.Market;
import com.model.kalshi.Order;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;

@Service
public class ApplyStrat {

    private final FetchCrypto fetchCrypto;
    private final KalshiService kalshiService;
    private volatile Double offsetPrice;
    private GetEventResponse getEventResponse;
    private CreateOrderResponse getOrderResponse;
    @Value("${strat.leaveOnGoodMultiplierTime}")
    private Integer leaveOnGoodMultiplierTime;
    @Value("${strat.leaveOnGoodMultiplier}")
    private Double leaveOnGoodMultiplier;
    @Value("${strat.leaveOnBadMultiplierTime}")
    private Integer leaveOnBadMultiplierTime;
    @Value("${strat.leaveOnBadMultiplier}")
    private Double leaveOnBadMultiplier;
    @Value("${strat.buyPercentDiff}")
    private Double buyPercentDiff;
    @Value("${strat.yoloPriceRange}")
    private Integer yoloPriceRange;
    @Value("${strat.yoloMultiplier}")
    private double yoloMultiplier;
    @Value("${strat.longestYesStreak}")
    private Integer longestYesStreak;
    @Value("${strat.longestNoStreak")
    private Integer longestNoStreak;

    public ApplyStrat(FetchCrypto fetchCrypto, KalshiService kalshiService) {
        this.fetchCrypto = fetchCrypto;
        this.kalshiService = kalshiService;
    }

    // Fires at :00, :15, :30, :45
    @Scheduled(cron = "${schedule.cron.on-the-quarter}", zone = "${schedule.timezone}")
    public void runOnQuarter() {
        offsetPrice = fetchCrypto.getBitcoinPrice();
    }
    // Fires at :05, :20, :35, :50 — but only after quarter job has run
    @Scheduled(cron = "${schedule.cron.offset}", zone = "${schedule.timezone}")
    public void runOnOffset() {
        Double price = fetchCrypto.getBitcoinPrice();
        boolean buyORno = processPrice(price);
        if (buyORno) {
            buy();
        }
    }
    // Fire at a defined interval, this will likely be configured to 1 to 2 mins
    public void runOnBuy(){
        if(safeHandle()){
            //sell(contract);
        }
    }

    @Scheduled(cron = "${schedule.cron.yolo}", zone = "${schedule.timezone}")
    public void yoloInterval() {
        yolo();
    }

    private boolean processPrice(Double price) {

        double percentDiff = ((price - offsetPrice) / offsetPrice)*100;
        double priceDiff = price - offsetPrice;
        System.out.printf("""
            
            ===== BTC PRICE ANALYSIS =====
            Baseline Price              : %.2f
            Current Price               : %.2f
            Price Change                : %.2f
            Percent Change              : %.4f%%
            buyPercentDiffAsPercent     : %.4f%%
            ==============================
            
            """,
                offsetPrice,
                price,
                priceDiff,
                Math.abs(percentDiff),
                buyPercentDiff
        );
        if(Math.abs(percentDiff) > buyPercentDiff) {
            //depending on whether the percentDiff is positive or negative
            // positive buy yes
            // negative buy no
            System.out.println("Can Bet");
            if(percentDiff < 0) {
                System.out.println("Buying Below");
            } else {
                System.out.println("Buying Above");
            }
            return true;
        } else{
            System.out.println("No room to flex, not buying\n");
            return false;
        }
    }

    // optimization: we know the time and how long it has pass, just need a counter to track because this is fetched every minute
    // checked every minute once a bet placed
    // if time is short AND price diff is still high, cut lost
    public boolean safeHandle() {
        if (getEventResponse == null || getOrderResponse == null) return false;
        Market market = getEventResponse.getMarkets().getFirst();
        Order order = getOrderResponse.getOrder();
        if (market == null) return false;
        if (order == null) return false;
        long now = Instant.now().getEpochSecond();
        long closeTime = market.getClose_time().toEpochSecond();
        long secondsUntilClose = closeTime - now;
        double yesPrice = Double.parseDouble(order.getYesPriceDollars());
        double noPrice = Double.parseDouble(order.getNoPriceDollars());
        boolean isYes = order.getOutcomeSide().equals("yes");
        if (Math.abs(secondsUntilClose) < leaveOnBadMultiplierTime) {
            if ((isYes && noPrice - yesPrice > leaveOnBadMultiplier) || (!isYes && yesPrice - noPrice < leaveOnBadMultiplier)) {
                System.out.printf("""
                        ===== YOLO BET =====
                        Seconds until close : %d
                        Threshold           : %.2f
                        Action              : Placing high-multiplier bet
                        ====================
                        %n""", secondsUntilClose, leaveOnBadMultiplier);

                return true;
            }
        }
        System.out.printf("safeHandle skipped — only %d seconds until close (threshold: %.2f)%n",
                secondsUntilClose, leaveOnBadMultiplier);
        if (Math.abs(secondsUntilClose) > leaveOnGoodMultiplierTime) {
            if ((isYes && yesPrice - noPrice > leaveOnGoodMultiplierTime) || (!isYes && noPrice - yesPrice > leaveOnGoodMultiplierTime)) {
                sell();
                System.out.printf("""
                        ===== YOLO BET =====
                        Seconds until close : %d
                        Threshold           : %.2f
                        Action              : Placing high-multiplier bet
                        ====================
                        %n""", secondsUntilClose, leaveOnGoodMultiplier);

                return true;
            }
        }
        System.out.printf("YOLO skipped — only %d seconds until close (threshold: %.2f)%n",
                secondsUntilClose, leaveOnGoodMultiplier);
        return false;
    }
    // check last minute
    // take into account multiplier. when price is at a configurable negligible range from the previous price. place small money on the high multiplier side
    public void yolo() {
        Market market = getEventResponse.getMarkets().getFirst();
        Double price = fetchCrypto.getBitcoinPrice();
        double yesAsk = Double.parseDouble(market.getYes_ask_dollars());
        double yesPayoutRatio = 1.0 / yesAsk;
        double noAsk = Double.parseDouble(market.getNo_ask_dollars());
        double noPayoutRatio = 1.0 / noAsk;
        if(price - offsetPrice <= yoloPriceRange) {
            if(yesPayoutRatio > yoloMultiplier) {
                 // buy(yes);
            }
            if(noPayoutRatio > yoloMultiplier) {
                // buy(no)
            }
        }

    }
    // take into account the up/down streak, if above configurable number ~ the historic maximum number of down/up - buy the opposite
    public boolean giveortake(){
        return false;
    }
    // call kalshi service create order to buy yes or no on the bet
    public void buy(){

    }
    // call kalshi service to sell order
    public void sell(){

    }
    public void getKalshiBets(){
        String eventTicker = kalshiService.latestBtc15MinEventTicker();
        getEventResponse = kalshiService.getBTCEvent(eventTicker);
        if (getEventResponse == null) {
            System.out.println("No event found for ticker: " + eventTicker);
            return;
        }
    }

}