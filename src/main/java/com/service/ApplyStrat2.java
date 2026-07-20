package com.service;

import com.Interface.PriceUpdatable;
import com.model.kalshi.*;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;

@Slf4j
@Service
@Profile("one-hour")
@RequiredArgsConstructor
public class ApplyStrat2 implements PriceUpdatable {
    private final FetchCrypto fetchCrypto;
    private final KalshiService kalshiService;
    private final VolatilityEstimator volatilityEstimator;
    // ─── Config ───────────────────────────────────────────────────────────────
    @Value("${strat.hourly.priceRange}")
    private int yoloPriceRange;
    @Value("${strat.hourly.multiplier}")
    private double yoloMultiplier;
    @Value("${strat.hourly.priceToSpend}")
    private int yoloPriceToSpend;
    @Value("${strat.hourly.minEdge}")
    private double minEdge;
    @Value("${strat.slippageCents}")
    private double slippageCents;
    // ─── State ────────────────────────────────────────────────────────────────
    private volatile List<Market> currentMarket;
    private volatile Order currentOrder;
    private volatile Double brtPrice;
    private volatile boolean bought = false;
    private volatile boolean priceReceived = false;
    private OpenPosition currentPosition;

    /**
     * Logs the active config once at startup - useful for confirming the right
     * properties profile actually loaded before the bot starts trading.
     */
    @PostConstruct
    public void logStartupConfig() {
        log.info("ApplyStrat2 (one-hour) initialized | priceRange: {} | multiplier: {}x | " +
                        "priceToSpend: ${} | minEdge: {} | slippage: {}c",
                yoloPriceRange, yoloMultiplier, yoloPriceToSpend, minEdge, slippageCents);
    }
    // ─── Scheduled Jobs ───────────────────────────────────────────────────────

    /**
     * Snapshot the market list and reset the volatility window at the top of each hour.
     */
    @Scheduled(cron = "${schedule.cron.on-the-quarter}", zone = "${schedule.timezone}")
    public void runOnQuarter() {
        log.info("Hour tick triggered — refreshing market list and resetting state");
        currentMarket = fetchCurrentMarket();
        if (currentMarket != null) {
            log.info("Loaded {} markets for this hour", currentMarket.size());
        }
        if (bought) {
            log.info("Clearing stale 'bought' flag from previous hour");
            this.bought = false;
        }
        volatilityEstimator.reset();
        priceReceived = false;
        log.info("Hour tick complete — baseline state reset, volatility window cleared");
    }

    @Scheduled(cron = "${schedule.cron.window-first}", zone = "${schedule.timezone}")
    @Scheduled(cron = "${schedule.cron.window-second}", zone = "${schedule.timezone}")
    public synchronized void runYolo() {
        log.debug("runYolo triggered — priceReceived: {}, bought: {}", priceReceived, bought);
        if (!priceReceived) {
            log.info("Yolo skipped — BRT price not yet received");
            return;
        }
        currentMarket = fetchCurrentMarket(); // fetch fresh market
        if (currentMarket == null || currentMarket.isEmpty()) {
            log.info("Yolo skipped — market not found");
            return;
        }
        // if already bought, safeguard handles exits separately (see note below)
        if (this.bought) {
            log.info("yolo skipped - already bought - safe guarding this order");
            return;
        }
        yolo();
    }

    // ─── Strat ───────────────────────────────────────────────────────────────
    private void yolo() {
        double price = this.brtPrice;
        Market market = getClosestMarket(currentMarket, price);
        if (market == null) {
            log.info("Yolo skipped — no market found near price {}", price);
            return;
        }
        log.debug("Closest market selected — ticker: {} | strike: {}", market.getTicker(), market.getFloor_strike());
        double yesAsk = Double.parseDouble(market.getYes_ask_dollars());
        double noAsk = Double.parseDouble(market.getNo_ask_dollars());
        double yesPriceWithSlippage = toPriceWithSlippage(yesAsk);
        double noPriceWithSlippage = toPriceWithSlippage(noAsk);
        Double sigma = volatilityEstimator.sigmaPerSqrtSecond();
        if (sigma == null) {
            log.info("Yolo skipped — not enough vol data yet ({} ticks)", volatilityEstimator.tickCount());
            return;
        }
        long secondsRemaining = market.getClose_time().toEpochSecond() - Instant.now().getEpochSecond();
        if (secondsRemaining <= 0) {
            log.warn("Yolo skipped — market already closed or clock skew (secondsRemaining={})", secondsRemaining);
            return;
        }
        double distanceToStrike = Math.abs(price - market.getFloor_strike());
        if (distanceToStrike > yoloPriceRange) {
            log.info("Yolo skipped — distance to strike {} exceeds range {}", distanceToStrike, yoloPriceRange);
            return;
        }
        Double probYes = GbmProbabilityModel.probAboveStrike(price, market.getFloor_strike(), sigma, secondsRemaining);
        if (probYes == null) {
            log.warn("Yolo skipped — GBM model returned null probability (sigma={}, secondsRemaining={})", sigma, secondsRemaining);
            return;
        }
        double probNo = 1.0 - probYes;
        double yesPayoutRatio = payoutRatio(yesAsk);
        double noPayoutRatio = payoutRatio(noAsk);
        double yesEdge = GbmProbabilityModel.edge(probYes, yesAsk);
        double noEdge = GbmProbabilityModel.edge(probNo, noAsk);
        log.info("Yolo — price: {} | strike: {} | secsLeft: {} | probYes: {} | yesAsk: {} ({}x, edge {}) | noAsk: {} ({}x, edge {})",
                price, market.getFloor_strike(), secondsRemaining,
                String.format("%.3f", probYes),
                yesAsk, String.format("%.2f", yesPayoutRatio), String.format("%.3f", yesEdge),
                noAsk, String.format("%.2f", noPayoutRatio), String.format("%.3f", noEdge));
        // pick whichever side has the bigger edge, not just "whichever check runs first"
        if (yesEdge > minEdge && yesEdge >= noEdge) {
            buy(market, "yes", (int) Math.floor(yoloPriceToSpend / yesPriceWithSlippage),
                    String.format("%.4f", yesPriceWithSlippage));
            this.bought = true;
        } else if (noEdge > minEdge && noEdge > yesEdge) {
            buy(market, "no", (int) Math.floor(yoloPriceToSpend / noPriceWithSlippage),
                    String.format("%.4f", noPriceWithSlippage));
            this.bought = true;
        } else {
            log.info("Decision: SKIP — neither side clears minEdge {} (yesEdge: {}, noEdge: {})", minEdge, yesEdge, noEdge);
        }
    }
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
    // NOTE: no exit/safeguard logic exists yet for this strategy - sell() and a
    // continuous safeGuard()-equivalent (bound to schedule.cron.safe-handle,
    // same as the 15-min service) still need to be added before this runs
    // unattended with real money. Flagging again since it's easy to lose track
    // of across all the changes made in this conversation.

    // ─── Helpers ──────────────────────────────────────────────────────────────
    private List<Market> fetchCurrentMarket() {
        String eventTicker = kalshiService.latestBtc1HourEventTicker();
        log.debug("Fetching market for ticker: {}", eventTicker);
        GetEventResponse res = kalshiService.getBTCEvent(eventTicker);
        if (res == null || res.getMarkets() == null || res.getMarkets().isEmpty()) {
            log.warn("No market found for ticker: {}", eventTicker);
            return null;
        }
        log.debug("Fetched {} markets for ticker {}", res.getMarkets().size(), eventTicker);
        return res.getMarkets();
    }

    private double payoutRatio(Double askDollars) {
        return 1.0 / askDollars;
    }

    private double toPriceWithSlippage(double askDollars) {
        return Math.min(askDollars + slippageCents, 0.98);
    }

    /**
     * Finds the market whose strike is closest to the current price.
     * Doesn't assume strike spacing, ordering, or a ".99" convention -
     * just searches directly, so it can't be thrown off if Kalshi changes any of that.
     */
    private Market getClosestMarket(List<Market> markets, double bitcoinPrice) {
        if (markets == null || markets.isEmpty()) {
            log.warn("getClosestMarket called with empty/null market list");
            return null;
        }
        return markets.stream()
                .min(Comparator.comparingDouble(m -> Math.abs(m.getFloor_strike() - bitcoinPrice)))
                .orElse(null);
    }

    private CreateOrderV2Request toV2Order(String ticker, String yesNoSide, String buySell, int count, String priceDollars) {
        boolean isBid = (yesNoSide.equals("yes") && buySell.equals("buy"))
                || (yesNoSide.equals("no") && buySell.equals("sell"));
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

    // update Latest Price
    public void updateBrtiPrice(Double price) {
        volatilityEstimator.addTick(price);
        brtPrice = price;
        boolean wasFirstTick = !priceReceived;
        priceReceived = true;
        if (wasFirstTick) {
            log.info("First BTC price tick received for this hour: {}", price);
        } else {
            log.debug("BTC price: {}", price);
        }
    }
}