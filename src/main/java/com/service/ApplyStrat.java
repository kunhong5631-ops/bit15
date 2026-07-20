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
    private double buyPercentDiff;
    @Value("${strat.yoloPriceRange}")
    private int yoloPriceRange;
    @Value("${strat.yoloMultiplier}")
    private double yoloMultiplier;
    @Value("${strat.longestYesStreak}")
    private int longestYesStreak;
    @Value("${strat.longestNoStreak}")
    private int longestNoStreak;
    @Value("${strat.leaveOnGoodMultiplierTime}")
    private int leaveOnGoodMultiplierTime;
    @Value("${strat.leaveOnGoodMultiplier}")
    private double leaveOnGoodMultiplier;
    @Value("${strat.priceToLeaveWhenHighTime}")
    private double priceToLeaveWhenHighTime;
    @Value("${strat.leaveOnBadMultiplierTime}")
    private int leaveOnBadMultiplierTime;
    @Value("${strat.priceToLeaveWhenLowTime}")
    private double priceToLeaveWhenLowTime;
    @Value("${strat.stopLossPercent}")
    private double stopLossPercent;
    @Value("${strat.yoloPriceToSpend}")
    private int yoloPriceToSpend;
    @Value("${strat.priceToSpend}")
    private int priceToSpend;
    @Value("${strat.slippageCents}")
    private double slippageCents;
    @Value("${strat.tooLittleProfitToBeConsidered}")
    private double tooLittleProfitToBeConsidered;
    // ─── State ────────────────────────────────────────────────────────────────
    private volatile Double baselinePrice;
    private volatile Market currentMarket;
    private volatile Order currentOrder;
    private volatile Double brtPrice;
    private volatile boolean bought = false;
    private volatile boolean priceReceived = false;
    private volatile boolean bitcoinPriceFetchedFromOtherSource = false;
    private volatile Double medianBitCoinPriceFromOtherSource;
    private OpenPosition currentPosition;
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
        bitcoinPriceFetchedFromOtherSource = false;
    }

    // :14:07 to 15 , :29:07 to 30, :44:07 to 45:, :59:07 to 60 — last-minute high-multiplier play //
    // priceReceived is placed to fix the below issue but the first interval i.e 14:07, 29:07 will be skipped - fix
    @Scheduled(cron = "${schedule.cron.window-first}", zone = "${schedule.timezone}")
    @Scheduled(cron = "${schedule.cron.window-second}", zone = "${schedule.timezone}")
    public void runYolo() {
        if (!priceReceived) {
            log.info("Yolo skipped — BRT price not yet received");
            return;
        }
        currentMarket = fetchCurrentMarket(); // fetch fresh market
        if (!bitcoinPriceFetchedFromOtherSource) {
            this.medianBitCoinPriceFromOtherSource = getMedianBitcoinPrice();
            log.info("Fetched median Bitcoin price from external sources: {}", medianBitCoinPriceFromOtherSource);
        }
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
        double yesPriceWithSlippage = toPriceWithSlippage(yesAsk);
        double noPriceWithSlippage = toPriceWithSlippage(noAsk);
        double yesPayoutRatio = payoutRatio(yesAsk);
        double noPayoutRatio = payoutRatio(noAsk);
        double priceDelta = Math.abs(price - baselinePrice);
        log.info("Yolo — delta: {} | yes ask: {} - yes: {}x | no ask: {} - no: {}x", priceDelta, yesAsk, yesPayoutRatio, noAsk, noPayoutRatio);
        if (priceDelta > yoloPriceRange) {
            log.info("Yolo skipped — price delta {} exceeds range {}", priceDelta, yoloPriceRange);
            return;
        }
        if (yesPayoutRatio > yoloMultiplier) {
            buy(currentMarket, "yes", (int) Math.floor(yoloPriceToSpend / yesPriceWithSlippage), currentMarket.getYes_ask_dollars());
            this.bought = true;
        } else if (noPayoutRatio > yoloMultiplier) {
            buy(currentMarket, "no", (int) Math.floor(yoloPriceToSpend / noPriceWithSlippage), currentMarket.getNo_ask_dollars());
            this.bought = true;
        }
        // this kind of kills the high multiplier strat, need to figure out a way
        // where if a buy was trigger only because of price range
        // the algo will still want to keep looking at the multipliers and buy more if needed
        // solve - only buy IF the profit exceeds some amount
//        if (yesPayoutRatio > yoloMultiplier && baselinePrice < medianBitCoinPriceFromOtherSource) {
//            log.info("BUYING YES — high multiplier {}x > {}x threshold & baseline ${} below median ${}",
//                    yesPayoutRatio, yoloMultiplier, baselinePrice, medianBitCoinPriceFromOtherSource);
//            buy(currentMarket, "yes", (int) Math.floor(yoloPriceToSpend / yesAsk), currentMarket.getYes_ask_dollars());
//            this.bought = true;
//        } else if (noPayoutRatio > yoloMultiplier && baselinePrice > medianBitCoinPriceFromOtherSource) {
//            log.info("BUYING NO — high multiplier {}x > {}x threshold & baseline ${} above median ${}",
//                    noPayoutRatio, yoloMultiplier, baselinePrice, medianBitCoinPriceFromOtherSource);
//            buy(currentMarket, "no", (int) Math.floor(yoloPriceToSpend / noAsk), currentMarket.getNo_ask_dollars());
//            this.bought = true;
//        } else if (baselinePrice < medianBitCoinPriceFromOtherSource && 1 - yesAsk > tooLittleProfitToBeConsidered) {
//            log.info("BUYING YES — baseline ${} below median ${} & profit margin {} > {} min threshold",
//                    baselinePrice, medianBitCoinPriceFromOtherSource, 1 - yesAsk, tooLittleProfitToBeConsidered);
//            buy(currentMarket, "yes", (int) Math.floor(yoloPriceToSpend / yesAsk), currentMarket.getYes_ask_dollars());
//            this.bought = true;
//        } else if (baselinePrice > medianBitCoinPriceFromOtherSource && 1 - noAsk > tooLittleProfitToBeConsidered) {
//            log.info("BUYING NO — baseline ${} above median ${} & profit margin {} > {} min threshold",
//                    baselinePrice, medianBitCoinPriceFromOtherSource, 1 - noAsk, tooLittleProfitToBeConsidered);
//            buy(currentMarket, "no", (int) Math.floor(yoloPriceToSpend / noAsk), currentMarket.getNo_ask_dollars());
//            this.bought = true;
//        } else {
//            log.info("BUY skipped — yes: {}x | no: {}x | baseline: ${} | median: ${} | yes margin: {} | no margin: {}",
//                    yesPayoutRatio, noPayoutRatio, baselinePrice, medianBitCoinPriceFromOtherSource,
//                    1 - yesAsk, 1 - noAsk);
//        }
    }

    private double getMedianBitcoinPrice() {
        double[] prices = fetchCrypto.fetchAll();
        this.bitcoinPriceFetchedFromOtherSource = true;
        Arrays.sort(prices);
        int n = prices.length;
        if (n % 2 == 0) {
            return (prices[n / 2 - 1] + prices[n / 2]) / 2.0;
        } else {
            return prices[n / 2];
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
        CreateOrderV2Request request = toV2Order(market.getTicker(), side, "buy", count, price);
        CreateOrderV2Response response = kalshiService.createOrder(request);
        if (response == null) {
            log.error("Order failed — null response for {} {} x{}", side, market.getTicker(), count);
            return;
        }
        currentPosition = new OpenPosition(market.getTicker(), side, response);

        log.info("Bought {} | ticker: {} | filled: {} | avgPrice: ${}",
                side,
                market.getTicker(),
                response.getFillCount(),
                response.getAverageFillPrice()
        );
    }

    private void sell() {
        if (currentPosition == null) {
            log.warn("SELL skipped - currentPosition is null");
            return;
        }
        double filledContracts = Double.parseDouble(currentPosition.getOrderResponse().getFillCount());
        log.info("Preparing SELL order | ticker={} | outcomeSide={} | filledContracts={} | orderId={}",
                currentPosition.getTicker(),
                currentPosition.getOutcomeSide(),
                filledContracts,
                currentPosition.getOrderResponse().getOrderId());

        CreateOrderV2Request request = toV2Order(
                currentPosition.getTicker(),
                currentPosition.getOutcomeSide(),
                "sell",
                (int) filledContracts,
                currentPosition.getOrderResponse().getAverageFillPrice()   // exit at your own fill price, or fetch current market price
        );

        kalshiService.createOrder(request);
        log.info("SELL submitted | ticker={} | side={} | count={}",
                request.getTicker(), request.getSide(), request.getCount());
        currentPosition = null;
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

    private double toPriceWithSlippage(double askDollars) {
        return Math.min(askDollars + slippageCents, 0.98);
    }
    private CreateOrderV2Request toV2Order(String ticker, String yesNoSide, String buySell, int count, String priceDollars) {
        boolean isBid = (yesNoSide.equals("yes") && buySell.equals("buy"))
                || (yesNoSide.equals("no")  && buySell.equals("sell"));

        String v2Side = isBid ? "bid" : "ask";
        String v2Price = yesNoSide.equals("yes") ? priceDollars : oneMinus(priceDollars);

        CreateOrderV2Request req = new CreateOrderV2Request(
                ticker, v2Side, String.format("%.2f", (double) count), v2Price);
        req.setClientOrderId(java.util.UUID.randomUUID().toString());
        req.setTimeInForce("good_till_canceled");
        req.setSelfTradePreventionType("taker_at_cross");
        req.setSubaccount(0);
        req.setExchangeIndex(0);
        return req;
    }

    private String oneMinus(String priceDollars) {
        java.math.BigDecimal price = new java.math.BigDecimal(priceDollars);
        return java.math.BigDecimal.ONE.subtract(price)
                .setScale(4, java.math.RoundingMode.HALF_UP)
                .toPlainString();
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