package com.service;

import com.Interface.PriceUpdatable;
import com.model.kalshi.*;
import com.util.PriceUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.util.List;

import static com.util.PriceUtils.payoutRatio;

@Slf4j
@Service
@Profile("fifteen-min")
@ConditionalOnProperty(name = "strat1.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
public class ApplyStrat implements PriceUpdatable {
    private final FetchCrypto fetchCrypto;
    private final KalshiService kalshiService;
    private final OrderExecutor orderExecutor;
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
    private void runOnQuarter() {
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
    private void runYolo() {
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
        double yesPriceWithSlippage = PriceUtils.withSlippage(yesAsk, slippageCents);
        double noPriceWithSlippage = PriceUtils.withSlippage(noAsk, slippageCents);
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
    }

    private double getMedianBitcoinPrice() {
        double[] prices = fetchCrypto.fetchAll();
        this.bitcoinPriceFetchedFromOtherSource = true;
        return PriceUtils.median(prices);
    }

    // ─── Orders ───────────────────────────────────────────────────────────────

    private void buy(Market market, String side, Integer count, String price) {
        OpenPosition position = orderExecutor.buy(market.getTicker(), side, count, new BigDecimal(price));
        if (position != null) {
            currentPosition = position;
        }
    }

    private void sell() {
        if (currentPosition == null) {
            log.warn("SELL skipped - currentPosition is null");
            return;
        }
        // exits at your own fill price; could fetch the current market price instead
        orderExecutor.sell(currentPosition);
        currentPosition = null;
    }

    //leaveOnBadMultiplierTime is set to 0 and leaveOnGoodMultiplierTime is set to 99999 cuz they are not applicable for now
    private void safeGuard() {
        if (currentMarket == null || currentOrder == null) return;
        double price = this.brtPrice;
        double priceDelta = Math.abs(price - baselinePrice);
        long secondsLeft = PriceUtils.secondsUntil(currentMarket.getClose_time());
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
        List<Market> markets = kalshiService.getEventMarkets(eventTicker);
        if (markets.isEmpty()) {
            log.warn("No market found for ticker: {}", eventTicker);
            return null;
        }
        return markets.getFirst();
    }

    // update Latest Price
    public void updateBrtiPrice(Double price) {
        this.brtPrice = price;
        this.priceReceived = true;
        log.info("BRTI price updated: ${}", price);
    }

}