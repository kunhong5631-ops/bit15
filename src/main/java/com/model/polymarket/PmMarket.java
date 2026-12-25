package com.model.polymarket;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * One Polymarket US market (one strike of a ladder), as returned by the public gateway.
 *
 * Polymarket US has a single instrument per market, the YES side: every quote and order price is the
 * YES price, and NO is the other side of it (NO ask = 1 - YES bid, NO bid = 1 - YES ask).
 */
@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class PmMarket {
    private String slug;
    private String question;
    private String title;
    /** When the market opened for trading. */
    private OffsetDateTime startDate;
    /** Instrument expiration: 30 minutes after the settlement instant. */
    private OffsetDateTime endDate;
    private Boolean closed;
    private String status;
    private PmAmount bestBidQuote;
    private PmAmount bestAskQuote;
    private AssetPriceTerms assetPriceTerms;
    private Double minimumTradeQty;
    private Double orderPriceMinTickSize;

    @Getter
    @Setter
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class AssetPriceTerms {
        /** e.g. ASSET_PRICE_MARKET_TYPE_ABOVE_BELOW */
        private String marketType;
        /** hourly | daily | weekly ... */
        private String horizon;
        /** Settlement instant (trading ends here). */
        private OffsetDateTime windowEnd;
        private PmAmount strike;
        private PmAmount settlementPrice;
    }

    /** Strike in dollars for an above/below market, else null. */
    public Double strike() {
        if (assetPriceTerms == null || assetPriceTerms.getStrike() == null) {
            return null;
        }
        BigDecimal v = assetPriceTerms.getStrike().decimal();
        return v == null ? null : v.doubleValue();
    }

    public boolean isAboveBelow() {
        return assetPriceTerms != null && "ASSET_PRICE_MARKET_TYPE_ABOVE_BELOW".equals(assetPriceTerms.getMarketType());
    }

    public BigDecimal yesBid() {
        return bestBidQuote == null ? null : bestBidQuote.decimal();
    }

    public BigDecimal yesAsk() {
        return bestAskQuote == null ? null : bestAskQuote.decimal();
    }

    /** Cheapest NO: 1 - best YES bid, or null when nobody bids for YES. */
    public BigDecimal noAsk() {
        BigDecimal bid = yesBid();
        return bid == null || bid.signum() <= 0 ? null : BigDecimal.ONE.subtract(bid);
    }

    /** Best price a NO sells for: 1 - best YES ask, or null when nobody offers YES. */
    public BigDecimal noBid() {
        BigDecimal ask = yesAsk();
        return ask == null || ask.signum() <= 0 ? null : BigDecimal.ONE.subtract(ask);
    }

    /** Settlement instant (trading stops), falling back to the expiration. */
    public OffsetDateTime settlementTime() {
        return assetPriceTerms != null && assetPriceTerms.getWindowEnd() != null ? assetPriceTerms.getWindowEnd() : endDate;
    }
}
