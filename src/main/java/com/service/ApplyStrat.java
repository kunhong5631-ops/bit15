package com.service;

import com.model.kalshi.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class ApplyStrat {
    private final FetchCrypto fetchCrypto;
    private final KalshiService kalshiService;
    // ─── Config ───────────────────────────────────────────────────────────────
    @Value("${strat.buyPercentDiff}")
    private Double buyPercentDiff;
    @Value("${strat.yoloPriceRange}")
    private Integer yoloPriceRange;
    @Value("${strat.yoloMultiplier}")
    private Double yoloMultiplier;
    @Value("${strat.longestYesStreak}")
    private Integer longestYesStreak;
    @Value("${strat.longestNoStreak}")
    private Integer longestNoStreak;
    @Value("${strat.leaveOnGoodMultiplierTime}")
    private Integer leaveOnGoodMultiplierTime;
    @Value("${strat.leaveOnGoodMultiplier}")
    private Double leaveOnGoodMultiplier;
    @Value("${strat.priceToLeaveWhenHighTime}")
    private Double priceToLeaveWhenHighTime;
    @Value("${strat.leaveOnBadMultiplierTime}")
    private Integer leaveOnBadMultiplierTime;
    @Value("${strat.priceToLeaveWhenLowTime}")
    private Double priceToLeaveWhenLowTime;
    @Value("${strat.stopLossPercent}")
    private Double stopLossPercent;
    @Value("${strat.yoloPriceToSpend}")
    private Integer yoloPriceToSpend;
    @Value("${strat.priceToSpend}")
    private Integer priceToSpend;
    // ─── State ────────────────────────────────────────────────────────────────
    private volatile Double baselinePrice;
    private volatile Market currentMarket;
    private volatile Order currentOrder;
    private volatile Double brtPrice;
    private volatile boolean bought = false;
    private volatile boolean priceReceived = false;
    // ─── Scheduled Jobs ───────────────────────────────────────────────────────

    /**
     * :01, :16, :31, :46 — snapshot baseline price and load market
     */
    @Scheduled(cron = "${schedule.cron.on-the-quarter}", zone = "${schedule.timezone}")
    public void runOnQuarter() {
        currentMarket = fetchCurrentMarket();
        baselinePrice = currentMarket.getFloor_strike();
        if (bought) {
            this.bought = false;
        }
        log.info("Quarter tick — baseline: ${}", baselinePrice);
        priceReceived = false;
    }
//    /** :05, :20, :35, :50 — evaluate and buy if conditions met */
//    @Scheduled(cron = "${schedule.cron.offset}", zone = "${schedule.timezone}")
//    public void runOnOffset() {
//        if (baselinePrice == null || currentMarket == null) {
//            log.warn("Offset tick skipped — baseline or market not ready");
//            return;
//        }
//        Double price = getAveragePrice();
//        currentMarket = fetchCurrentMarket();
//        evaluateAndBuy(price);
//    }
//    /** Configurable interval — check if we should exit position */
//    @Scheduled(cron = "${schedule.cron.safe-handle}", zone = "${schedule.timezone}")
//    public void runSafeHandle() {
//        Double BTCPriceFromCMC = fetchCrypto.getBitcoinPriceFromCoinMarketCap();
//        Double BTCPriceFromCoinBase = fetchCrypto.getBitcoinPriceFromCoinBase();
//        Double BTCPriceFromKraken = fetchCrypto.getBitCoinPriceFromKraken();
//        Double BTCPriceFromBitStamp = fetchCrypto.getBitCoinPriceFromBitstamp();
//        double[] prices = {
//                BTCPriceFromCMC,
//                BTCPriceFromCoinBase,
//                BTCPriceFromKraken,
//                BTCPriceFromBitStamp
//        };
//
//        Arrays.sort(prices);
//        double medianPrice = (prices[1] + prices[2]) / 2.0;
//        double averagePrice = (BTCPriceFromCMC+ BTCPriceFromCoinBase + BTCPriceFromKraken + BTCPriceFromBitStamp ) / 4;
//        System.out.println("Time: " + LocalDateTime.now() + " BTCPriceFromCMC: " + BTCPriceFromCMC);
//        System.out.println("Time: " + LocalDateTime.now() + " BTCPriceFromCoinBase: " + BTCPriceFromCoinBase);
//        System.out.println("Time: " + LocalDateTime.now() + " BTCPriceFromKraken: " + BTCPriceFromKraken);
//        System.out.println("Time: " + LocalDateTime.now() + " BTCPriceFromBitStamp: " + BTCPriceFromBitStamp);
//        System.out.println("Time: " + LocalDateTime.now() + " Average Price: " + averagePrice);
//        System.out.println("Time: " + LocalDateTime.now() + " Medium Price: " + medianPrice);
//        System.out.println("==================================================================");
//        if (!hasActivePosition()) return;
//        if (shouldExit()) sell(currentMarket, currentOrder.getOutcomeSide());
//    }

    // :14:07 to 15 , :29:07 to 30, :44:07 to 45:, :59:07 to 60 — last-minute high-multiplier play //
    // priceReceived is placed to fix the below issue but the first interval i.e 14:07, 29:07 will be skipped - fix
    // Edge case where brti price is from the last iteration, not good
    @Scheduled(cron = "${schedule.cron.yolo}", zone = "${schedule.timezone}")
    public void runYolo() {
        if (!priceReceived) {
            log.info("Yolo skipped — BRT price not yet received");
            return;
        }
        currentMarket = fetchCurrentMarket(); // fetch fresh market
        if (currentMarket == null) {
            log.info("Yolo skipped — market not found");
            return;
        }
        if (baselinePrice == null) {
            baselinePrice = currentMarket.getFloor_strike();
            log.info("Setting the baseline price to ${}", baselinePrice);
        }
        // if already bought, run safeguard function to prep selling
        if (this.bought) {
            log.info("yolo skipped - already bought - safe guarding this order");
//            safeGuard();
            return;
        }
        yolo();
    }

    // ─── Strat ───────────────────────────────────────────────────────────────
    private void yolo() {
        double price = this.brtPrice;
        log.info("Current Market: {}", currentMarket);
        double yesAsk = Double.parseDouble(currentMarket.getYes_ask_dollars());
        double noAsk = Double.parseDouble(currentMarket.getNo_ask_dollars());
        double yesPayoutRatio = payoutRatio(yesAsk);
        double noPayoutRatio = payoutRatio(noAsk);
        double priceDelta = Math.abs(price - baselinePrice);
        log.info("Yolo — delta: {} | yes ask: {} - yes: {}x | no ask: {} - no: {}x", priceDelta, yesAsk, yesPayoutRatio, noAsk, noPayoutRatio);
        if (priceDelta > yoloPriceRange) {
            log.info("Yolo skipped — price delta {} exceeds range {}", priceDelta, yoloPriceRange);
            return;
        }
        if (yesPayoutRatio > yoloMultiplier) {
            buy(currentMarket, "yes", (int) Math.floor(yoloPriceToSpend / yesAsk), currentMarket.getYes_ask_dollars());
            this.bought = true;
        } else if (noPayoutRatio > yoloMultiplier) {
            buy(currentMarket, "no", (int) Math.floor(yoloPriceToSpend / noAsk), currentMarket.getNo_ask_dollars());
            this.bought = true;
        }
    }
//    private void earlyBird() {
//        log.info("Current Market: {}", currentMarket);
//        double price = this.brtPrice;
//        if (Math.abs(price - baselinePrice) > 8000) {
//            if ("placeHolderIstrue" && "payoutRatioisgreaterthan30percent") {
//                buy();
//            }
//        }
//    }
    // ─── Orders ───────────────────────────────────────────────────────────────

    private void buy(Market market, String side, Integer count, String price) {
        CreateOrderRequest request = new CreateOrderRequest(market.getTicker(), side, "buy");
        request.setCount(count);
        if (side.equals("yes")) {
            request.setYesPriceDollars(price);
        } else {
            request.setNoPriceDollars(price);
        }
        currentOrder = kalshiService.createOrder(request);
        if (currentOrder == null) {
            log.error("Order failed — null response for {} {} x{}", side, market.getTicker(), count);
            return;
        }
        // ─── unified log — works for both yes and no ──────────────────────────
        String priceDollars = side.equals("yes")
                ? currentOrder.getYesPriceDollars()
                : currentOrder.getNoPriceDollars();
        log.info("BUY {} | ticker: {} | filled: {} | price: ${}",
                currentOrder.getOutcomeSide(),
                currentOrder.getTicker(),
                currentOrder.getFillCountFp(),
                priceDollars
        );
    }

    private void sell() {
        if (currentOrder == null) {
            log.warn("SELL skipped - currentOrder is null");
            return;
        }
        double filledContracts = Double.parseDouble(currentOrder.getFillCountFp());
        log.info("Order details | fillCountFp={} | remainingCountFp={} | status={}",
                currentOrder.getFillCountFp(),
                currentOrder.getRemainingCountFp(),
                currentOrder.getStatus()
        );
        log.info("Preparing SELL order | ticker={} | outcomeSide={} | filledContracts={} | orderId={}",
                currentOrder.getTicker(),
                currentOrder.getOutcomeSide(),
                filledContracts,
                currentOrder.getOrderId()
        );
        CreateOrderRequest request = new CreateOrderRequest(
                currentOrder.getTicker(),
                currentOrder.getOutcomeSide(),
                "sell"
        );
        request.setCount((int) filledContracts);
        log.info("Submitting SELL | ticker={} | side={} | count={}",
                request.getTicker(),
                request.getSide(),
                request.getCount()
        );
        kalshiService.createOrder(request);
        log.info("SELL submitted successfully | ticker={} | side={} | count={}",
                request.getTicker(),
                request.getSide(),
                request.getCount()
        );
        currentOrder = null;
        log.info("Current order cleared");
    }

    //leaveOnBadMultiplierTime is set to 0 and leaveOnGoodMultiplierTime is set to 99999 cuz they are not applicable for now
    private void safeGuard() {
        if (currentMarket == null || currentOrder == null) return;
        double price = this.brtPrice;
        double priceDelta = Math.abs(price - baselinePrice);
        long secondsLeft = currentMarket.getClose_time().toEpochSecond() - Instant.now().getEpochSecond();
        boolean isYes = "yes".equalsIgnoreCase(currentOrder.getOutcomeSide());
        double currentMarketPayout = isYes ? payoutRatio(Double.parseDouble(currentMarket.getYes_ask_dollars()))
                : payoutRatio(Double.parseDouble(currentMarket.getNo_ask_dollars()));
        double entryPrice = isYes
                ? Double.parseDouble(currentOrder.getYesPriceDollars())
                : Double.parseDouble(currentOrder.getNoPriceDollars());
        double myPayout = payoutRatio(entryPrice);
        log.info("SafeGuard — {}s left | ratio: {} | entry: {} | stopLoss: {}x",
                secondsLeft, currentMarketPayout, entryPrice, myPayout - currentMarketPayout);
        double percentReturn = ((currentMarketPayout - myPayout) / myPayout) * 100;
        log.info("Current P/L: {}%", String.format("%.2f", percentReturn));
        // If the time left is less than leaveOnBadMultiplierTime
        // And if the price difference from the baseline price is greater than the priceToLeveWhenLowTime
        // And my lost has exceeded the stopLostPercent
        // sell immediately
        if (secondsLeft < leaveOnBadMultiplierTime && priceDelta > priceToLeaveWhenLowTime && percentReturn < stopLossPercent) {
            log.warn("Cutting loss — {}s left | ratio: {} | lost: {}",
                    secondsLeft, currentMarketPayout, percentReturn);
            sell();
            return;
        }
        // If the time left is greater than leaveOnBadMultiplierTime
        // And if the price difference is less than priceToLeaveWhenHighTime
        // And my profit exceeded the leaveOnGoodMultiplier
        // sell immediately
        if (secondsLeft > leaveOnGoodMultiplierTime && priceDelta < priceToLeaveWhenHighTime && percentReturn > leaveOnGoodMultiplier) {
            log.info("Taking profit — {}s left | ratio: {} | profit: {}", secondsLeft, currentMarketPayout, percentReturn);
            sell();
        }
    }
    // ─── Helpers ──────────────────────────────────────────────────────────────

    private Market fetchCurrentMarket() {
        String eventTicker = kalshiService.latestBtc15MinEventTicker();
        GetEventResponse res = kalshiService.getBTCEvent(eventTicker);
        if (res == null || res.getMarkets() == null || res.getMarkets().isEmpty()) {
            log.warn("No market found for ticker: {}", eventTicker);
            return null;
        }
        return res.getMarkets().getFirst();
    }

    private double payoutRatio(Double askDollars) {
        return 1.0 / askDollars;
    }
    // ─── Future Strategies ────────────────────────────────────────────────────

    /**
     * Bet against a streak longer than the historic max
     */
//    private boolean streakContrarian(List<Market> history) {
//        // TODO: count consecutive yes/no, bet opposite if > longestYesStreak / longestNoStreak
//        return false;
//    }
    public void updateBrtiPrice(Double price) {
        this.brtPrice = price;
        this.priceReceived = true;
        log.info("BRTI price updated: ${}", price);
    }
}