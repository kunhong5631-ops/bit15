package com.model.polymarket;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.Setter;

import java.time.OffsetDateTime;
import java.util.List;

/** GET /v1/events/slug/{slug} on the public gateway: the event with all its markets. */
@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class PmEventResponse {
    private Event event;

    @Getter
    @Setter
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Event {
        private String slug;
        private String title;
        private OffsetDateTime startDate;
        private OffsetDateTime endDate;
        private Boolean closed;
        private List<PmMarket> markets;
    }
}
