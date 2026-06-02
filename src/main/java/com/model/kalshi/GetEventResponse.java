package com.model.kalshi;

import lombok.Getter;
import lombok.Setter;

import java.util.List;

@Getter
@Setter
public class GetEventResponse {

    private Event event;
    private List<Market> markets;

}