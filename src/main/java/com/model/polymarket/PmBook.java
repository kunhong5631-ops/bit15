package com.model.polymarket;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;
import java.util.List;

/** GET /v1/markets/{slug}/book on the public gateway. Levels are YES prices, best first. */
@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class PmBook {
    private MarketData marketData;

    @Getter
    @Setter
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class MarketData {
        private String marketSlug;
        private String state;
        private List<Level> bids;
        private List<Level> offers;
    }

    @Getter
    @Setter
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Level {
        private PmAmount px;
        private String qty;
    }

    public Level bestBid() {
        return best(marketData == null ? null : marketData.getBids());
    }

    public Level bestOffer() {
        return best(marketData == null ? null : marketData.getOffers());
    }

    private static Level best(List<Level> levels) {
        return levels == null || levels.isEmpty() ? null : levels.getFirst();
    }

    /** A level's size in whole contracts (0 if missing). */
    public static int wholeQty(Level level) {
        return level == null || level.getQty() == null ? 0 : new BigDecimal(level.getQty()).intValue();
    }
}
