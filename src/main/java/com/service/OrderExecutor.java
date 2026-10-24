package com.service;

import com.model.kalshi.CreateOrderV2Request;
import com.model.kalshi.CreateOrderV2Response;
import com.model.kalshi.OpenPosition;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.UUID;

/**
 * Places Kalshi orders in strategy terms ("buy 10 NO at 0.30") and translates them
 * into the V2 order format, which is expressed only on the YES leg.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderExecutor {
    public static final String GOOD_TILL_CANCELED  = "good_till_canceled";
    public static final String IMMEDIATE_OR_CANCEL = "immediate_or_cancel";

    private final KalshiService kalshiService;

    /**
     * Resting (GTC) buy. Returns the opened position, or null if Kalshi returned no response.
     */
    public OpenPosition buy(String ticker, String side, int count, BigDecimal priceDollars) {
        CreateOrderV2Response response = submit(ticker, side, "buy", count, priceDollars, GOOD_TILL_CANCELED);
        if (response == null) {
            log.error("Order failed — null response for {} {} x{}", side, ticker, count);
            return null;
        }
        log.info("Bought {} | ticker: {} | filled: {} | avgPrice: ${}",
                side, ticker, response.getFillCount(), fillPrice(side, response));
        return new OpenPosition(ticker, side, response);
    }

    /** Sells everything that filled in the position, at the position's average fill price. */
    public void sell(OpenPosition position) {
        CreateOrderV2Response buy = position.getOrderResponse();
        int filledContracts = (int) Double.parseDouble(buy.getFillCount());
        log.info("Preparing SELL order | ticker={} | outcomeSide={} | filledContracts={} | orderId={}",
                position.getTicker(), position.getOutcomeSide(), filledContracts, buy.getOrderId());
        submit(position.getTicker(), position.getOutcomeSide(), "sell", filledContracts,
                fillPrice(position.getOutcomeSide(), buy), GOOD_TILL_CANCELED);
        log.info("SELL submitted | ticker={} | side={} | count={}",
                position.getTicker(), position.getOutcomeSide(), filledContracts);
    }

    /**
     * Average fill price for the side actually traded, or null if nothing filled.
     * Kalshi reports average_fill_price on the YES leg (a NO buy at 0.022 comes back as 0.978),
     * so NO prices are 1 - that.
     */
    public static BigDecimal fillPrice(String side, CreateOrderV2Response response) {
        if (response == null || response.getAverageFillPrice() == null) {
            return null;
        }
        BigDecimal yesPrice = new BigDecimal(response.getAverageFillPrice());
        return side.equals("yes") ? yesPrice : BigDecimal.ONE.subtract(yesPrice);
    }

    /**
     * Low-level order placement.
     *
     * @param side         "yes" | "no" — the outcome you're trading
     * @param action       "buy" | "sell"
     * @param priceDollars limit price for that outcome (e.g. 0.30 for a NO at 30c)
     * @param timeInForce  GOOD_TILL_CANCELED | IMMEDIATE_OR_CANCEL
     */
    public CreateOrderV2Response submit(String ticker, String side, String action, int count,
                                        BigDecimal priceDollars, String timeInForce) {
        return kalshiService.createOrder(toV2Order(ticker, side, action, count, priceDollars, timeInForce));
    }

    /**
     * Resting maker-only order: post_only, good-till-canceled. Kalshi rejects it instead of letting
     * it cross the spread, so it never pays the taker fee. Cancel with KalshiService.cancelOrder.
     */
    public CreateOrderV2Response submitMaker(String ticker, String side, String action, int count,
                                             BigDecimal priceDollars) {
        CreateOrderV2Request req = toV2Order(ticker, side, action, count, priceDollars, GOOD_TILL_CANCELED);
        req.setPostOnly(true);
        return kalshiService.createOrder(req);
    }

    /** V2 orders are expressed on the YES leg: buying NO at p == asking YES at 1 - p. */
    private CreateOrderV2Request toV2Order(String ticker, String side, String action, int count,
                                           BigDecimal priceDollars, String timeInForce) {
        boolean isBid = (side.equals("yes") && action.equals("buy"))
                || (side.equals("no") && action.equals("sell"));
        BigDecimal yesPrice = side.equals("yes") ? priceDollars : BigDecimal.ONE.subtract(priceDollars);
        CreateOrderV2Request req = new CreateOrderV2Request(
                ticker, isBid ? "bid" : "ask", String.format("%.2f", (double) count),
                yesPrice.setScale(4, RoundingMode.HALF_UP).toPlainString());
        req.setClientOrderId(UUID.randomUUID().toString());
        req.setTimeInForce(timeInForce);
        req.setSelfTradePreventionType("taker_at_cross");
        // A sell should only ever close what we hold, never open the opposite side.
        // Kalshi rejects reduce_only on anything but immediate_or_cancel.
        boolean reduceOnly = action.equals("sell") && timeInForce.equals(IMMEDIATE_OR_CANCEL);
        req.setReduceOnly(reduceOnly ? Boolean.TRUE : null);
        req.setSubaccount(0);
        // exchange_index left unset so Kalshi routes to the shard that hosts the ticker;
        // hard-coding 0 gives "market_not_found" for markets on other shards.
        return req;
    }
}
