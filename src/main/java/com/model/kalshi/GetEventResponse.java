package com.model.kalshi;

import java.util.List;

public class GetEventResponse {

    private Event event;
    private List<Market> markets;

    public Event getEvent() {
        return event;
    }

    public void setEvent(Event event) {
        this.event = event;
    }

    public List<Market> getMarkets() {
        return markets;
    }

    public void setMarkets(List<Market> markets) {
        this.markets = markets;
    }
}