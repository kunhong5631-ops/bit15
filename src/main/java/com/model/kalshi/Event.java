package com.model.kalshi;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public class Event {

    private String event_ticker;

    private String series_ticker;

    private String sub_title;

    private String title;

    private String collateral_return_type;

    private Boolean mutually_exclusive;

    private String category;

    private OffsetDateTime strike_date;

    private String strike_period;

    private List<Market> markets;

    private Boolean available_on_brokers;

    private Map<String, Object> product_metadata;

    private OffsetDateTime last_updated_ts;

    private String fee_type_override;

    private Double fee_multiplier_override;

    private Integer exchange_index;

    // =========================
    // GETTERS AND SETTERS
    // =========================

    public String getEvent_ticker() {
        return event_ticker;
    }

    public void setEvent_ticker(String event_ticker) {
        this.event_ticker = event_ticker;
    }

    public String getSeries_ticker() {
        return series_ticker;
    }

    public void setSeries_ticker(String series_ticker) {
        this.series_ticker = series_ticker;
    }

    public String getSub_title() {
        return sub_title;
    }

    public void setSub_title(String sub_title) {
        this.sub_title = sub_title;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getCollateral_return_type() {
        return collateral_return_type;
    }

    public void setCollateral_return_type(String collateral_return_type) {
        this.collateral_return_type = collateral_return_type;
    }

    public Boolean getMutually_exclusive() {
        return mutually_exclusive;
    }

    public void setMutually_exclusive(Boolean mutually_exclusive) {
        this.mutually_exclusive = mutually_exclusive;
    }

    public String getCategory() {
        return category;
    }

    public void setCategory(String category) {
        this.category = category;
    }

    public OffsetDateTime getStrike_date() {
        return strike_date;
    }

    public void setStrike_date(OffsetDateTime strike_date) {
        this.strike_date = strike_date;
    }

    public String getStrike_period() {
        return strike_period;
    }

    public void setStrike_period(String strike_period) {
        this.strike_period = strike_period;
    }

    public List<Market> getMarkets() {
        return markets;
    }

    public void setMarkets(List<Market> markets) {
        this.markets = markets;
    }

    public Boolean getAvailable_on_brokers() {
        return available_on_brokers;
    }

    public void setAvailable_on_brokers(Boolean available_on_brokers) {
        this.available_on_brokers = available_on_brokers;
    }

    public Map<String, Object> getProduct_metadata() {
        return product_metadata;
    }

    public void setProduct_metadata(Map<String, Object> product_metadata) {
        this.product_metadata = product_metadata;
    }

    public OffsetDateTime getLast_updated_ts() {
        return last_updated_ts;
    }

    public void setLast_updated_ts(OffsetDateTime last_updated_ts) {
        this.last_updated_ts = last_updated_ts;
    }

    public String getFee_type_override() {
        return fee_type_override;
    }

    public void setFee_type_override(String fee_type_override) {
        this.fee_type_override = fee_type_override;
    }

    public Double getFee_multiplier_override() {
        return fee_multiplier_override;
    }

    public void setFee_multiplier_override(Double fee_multiplier_override) {
        this.fee_multiplier_override = fee_multiplier_override;
    }

    public Integer getExchange_index() {
        return exchange_index;
    }

    public void setExchange_index(Integer exchange_index) {
        this.exchange_index = exchange_index;
    }

}