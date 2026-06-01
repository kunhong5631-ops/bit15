package com.model.kalshi;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.ToString;

import java.time.OffsetDateTime;
import java.util.Map;

@ToString
@JsonIgnoreProperties(ignoreUnknown = true)
public class Market {

    private String ticker;
    private String event_ticker;
    private String market_type;

    private String title;
    private String subtitle;

    private String yes_sub_title;
    private String no_sub_title;

    private OffsetDateTime created_time;
    private OffsetDateTime updated_time;

    private OffsetDateTime open_time;
    private OffsetDateTime close_time;

    private OffsetDateTime expected_expiration_time;
    private OffsetDateTime expiration_time;
    private OffsetDateTime latest_expiration_time;

    private Integer settlement_timer_seconds;

    private String status;

    private String response_price_units;

    private String yes_bid_dollars;
    private String yes_bid_size_fp;

    private String yes_ask_dollars;
    private String yes_ask_size_fp;

    private String no_bid_dollars;
    private String no_ask_dollars;

    private String last_price_dollars;

    private String volume_fp;
    private String volume_24h_fp;

    private String result;

    private Boolean can_close_early;
    private Boolean fractional_trading_enabled;

    private String open_interest_fp;

    private String notional_value_dollars;

    private String previous_yes_bid_dollars;
    private String previous_yes_ask_dollars;
    private String previous_price_dollars;

    private String liquidity_dollars;

    private String settlement_value_dollars;
    private OffsetDateTime settlement_ts;

    private String expiration_value;

    private OffsetDateTime occurrence_datetime;

    private OffsetDateTime fee_waiver_expiration_time;

    private String early_close_condition;

    private String strike_type;

    private Double floor_strike;
    private Double cap_strike;

    private String functional_strike;

    private Map<String, Object> custom_strike;

    private String rules_primary;
    private String rules_secondary;

    private String mve_collection_ticker;

    private String primary_participant_key;

    private String price_level_structure;

    private Boolean is_provisional;

    private Integer exchange_index;

    // =========================
    // GETTERS AND SETTERS
    // =========================

    public String getTicker() {
        return ticker;
    }

    public void setTicker(String ticker) {
        this.ticker = ticker;
    }

    public String getEvent_ticker() {
        return event_ticker;
    }

    public void setEvent_ticker(String event_ticker) {
        this.event_ticker = event_ticker;
    }

    public String getMarket_type() {
        return market_type;
    }

    public void setMarket_type(String market_type) {
        this.market_type = market_type;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getSubtitle() {
        return subtitle;
    }

    public void setSubtitle(String subtitle) {
        this.subtitle = subtitle;
    }

    public String getYes_sub_title() {
        return yes_sub_title;
    }

    public void setYes_sub_title(String yes_sub_title) {
        this.yes_sub_title = yes_sub_title;
    }

    public String getNo_sub_title() {
        return no_sub_title;
    }

    public void setNo_sub_title(String no_sub_title) {
        this.no_sub_title = no_sub_title;
    }

    public OffsetDateTime getCreated_time() {
        return created_time;
    }

    public void setCreated_time(OffsetDateTime created_time) {
        this.created_time = created_time;
    }

    public OffsetDateTime getUpdated_time() {
        return updated_time;
    }

    public void setUpdated_time(OffsetDateTime updated_time) {
        this.updated_time = updated_time;
    }

    public OffsetDateTime getOpen_time() {
        return open_time;
    }

    public void setOpen_time(OffsetDateTime open_time) {
        this.open_time = open_time;
    }

    public OffsetDateTime getClose_time() {
        return close_time;
    }

    public void setClose_time(OffsetDateTime close_time) {
        this.close_time = close_time;
    }

    public OffsetDateTime getExpected_expiration_time() {
        return expected_expiration_time;
    }

    public void setExpected_expiration_time(OffsetDateTime expected_expiration_time) {
        this.expected_expiration_time = expected_expiration_time;
    }

    public OffsetDateTime getExpiration_time() {
        return expiration_time;
    }

    public void setExpiration_time(OffsetDateTime expiration_time) {
        this.expiration_time = expiration_time;
    }

    public OffsetDateTime getLatest_expiration_time() {
        return latest_expiration_time;
    }

    public void setLatest_expiration_time(OffsetDateTime latest_expiration_time) {
        this.latest_expiration_time = latest_expiration_time;
    }

    public Integer getSettlement_timer_seconds() {
        return settlement_timer_seconds;
    }

    public void setSettlement_timer_seconds(Integer settlement_timer_seconds) {
        this.settlement_timer_seconds = settlement_timer_seconds;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getResponse_price_units() {
        return response_price_units;
    }

    public void setResponse_price_units(String response_price_units) {
        this.response_price_units = response_price_units;
    }

    public String getYes_bid_dollars() {
        return yes_bid_dollars;
    }

    public void setYes_bid_dollars(String yes_bid_dollars) {
        this.yes_bid_dollars = yes_bid_dollars;
    }

    public String getYes_bid_size_fp() {
        return yes_bid_size_fp;
    }

    public void setYes_bid_size_fp(String yes_bid_size_fp) {
        this.yes_bid_size_fp = yes_bid_size_fp;
    }

    public String getYes_ask_dollars() {
        return yes_ask_dollars;
    }

    public void setYes_ask_dollars(String yes_ask_dollars) {
        this.yes_ask_dollars = yes_ask_dollars;
    }

    public String getYes_ask_size_fp() {
        return yes_ask_size_fp;
    }

    public void setYes_ask_size_fp(String yes_ask_size_fp) {
        this.yes_ask_size_fp = yes_ask_size_fp;
    }

    public String getNo_bid_dollars() {
        return no_bid_dollars;
    }

    public void setNo_bid_dollars(String no_bid_dollars) {
        this.no_bid_dollars = no_bid_dollars;
    }

    public String getNo_ask_dollars() {
        return no_ask_dollars;
    }

    public void setNo_ask_dollars(String no_ask_dollars) {
        this.no_ask_dollars = no_ask_dollars;
    }

    public String getLast_price_dollars() {
        return last_price_dollars;
    }

    public void setLast_price_dollars(String last_price_dollars) {
        this.last_price_dollars = last_price_dollars;
    }

    public String getVolume_fp() {
        return volume_fp;
    }

    public void setVolume_fp(String volume_fp) {
        this.volume_fp = volume_fp;
    }

    public String getVolume_24h_fp() {
        return volume_24h_fp;
    }

    public void setVolume_24h_fp(String volume_24h_fp) {
        this.volume_24h_fp = volume_24h_fp;
    }

    public String getResult() {
        return result;
    }

    public void setResult(String result) {
        this.result = result;
    }

    public Boolean getCan_close_early() {
        return can_close_early;
    }

    public void setCan_close_early(Boolean can_close_early) {
        this.can_close_early = can_close_early;
    }

    public Boolean getFractional_trading_enabled() {
        return fractional_trading_enabled;
    }

    public void setFractional_trading_enabled(Boolean fractional_trading_enabled) {
        this.fractional_trading_enabled = fractional_trading_enabled;
    }

    public String getOpen_interest_fp() {
        return open_interest_fp;
    }

    public void setOpen_interest_fp(String open_interest_fp) {
        this.open_interest_fp = open_interest_fp;
    }

    public String getNotional_value_dollars() {
        return notional_value_dollars;
    }

    public void setNotional_value_dollars(String notional_value_dollars) {
        this.notional_value_dollars = notional_value_dollars;
    }

    public String getPrevious_yes_bid_dollars() {
        return previous_yes_bid_dollars;
    }

    public void setPrevious_yes_bid_dollars(String previous_yes_bid_dollars) {
        this.previous_yes_bid_dollars = previous_yes_bid_dollars;
    }

    public String getPrevious_yes_ask_dollars() {
        return previous_yes_ask_dollars;
    }

    public void setPrevious_yes_ask_dollars(String previous_yes_ask_dollars) {
        this.previous_yes_ask_dollars = previous_yes_ask_dollars;
    }

    public String getPrevious_price_dollars() {
        return previous_price_dollars;
    }

    public void setPrevious_price_dollars(String previous_price_dollars) {
        this.previous_price_dollars = previous_price_dollars;
    }

    public String getLiquidity_dollars() {
        return liquidity_dollars;
    }

    public void setLiquidity_dollars(String liquidity_dollars) {
        this.liquidity_dollars = liquidity_dollars;
    }

    public String getSettlement_value_dollars() {
        return settlement_value_dollars;
    }

    public void setSettlement_value_dollars(String settlement_value_dollars) {
        this.settlement_value_dollars = settlement_value_dollars;
    }

    public OffsetDateTime getSettlement_ts() {
        return settlement_ts;
    }

    public void setSettlement_ts(OffsetDateTime settlement_ts) {
        this.settlement_ts = settlement_ts;
    }

    public String getExpiration_value() {
        return expiration_value;
    }

    public void setExpiration_value(String expiration_value) {
        this.expiration_value = expiration_value;
    }

    public OffsetDateTime getOccurrence_datetime() {
        return occurrence_datetime;
    }

    public void setOccurrence_datetime(OffsetDateTime occurrence_datetime) {
        this.occurrence_datetime = occurrence_datetime;
    }

    public OffsetDateTime getFee_waiver_expiration_time() {
        return fee_waiver_expiration_time;
    }

    public void setFee_waiver_expiration_time(OffsetDateTime fee_waiver_expiration_time) {
        this.fee_waiver_expiration_time = fee_waiver_expiration_time;
    }

    public String getEarly_close_condition() {
        return early_close_condition;
    }

    public void setEarly_close_condition(String early_close_condition) {
        this.early_close_condition = early_close_condition;
    }

    public String getStrike_type() {
        return strike_type;
    }

    public void setStrike_type(String strike_type) {
        this.strike_type = strike_type;
    }

    public Double getFloor_strike() {
        return floor_strike;
    }

    public void setFloor_strike(Double floor_strike) {
        this.floor_strike = floor_strike;
    }

    public Double getCap_strike() {
        return cap_strike;
    }

    public void setCap_strike(Double cap_strike) {
        this.cap_strike = cap_strike;
    }

    public String getFunctional_strike() {
        return functional_strike;
    }

    public void setFunctional_strike(String functional_strike) {
        this.functional_strike = functional_strike;
    }

    public Map<String, Object> getCustom_strike() {
        return custom_strike;
    }

    public void setCustom_strike(Map<String, Object> custom_strike) {
        this.custom_strike = custom_strike;
    }

    public String getRules_primary() {
        return rules_primary;
    }

    public void setRules_primary(String rules_primary) {
        this.rules_primary = rules_primary;
    }

    public String getRules_secondary() {
        return rules_secondary;
    }

    public void setRules_secondary(String rules_secondary) {
        this.rules_secondary = rules_secondary;
    }

    public String getMve_collection_ticker() {
        return mve_collection_ticker;
    }

    public void setMve_collection_ticker(String mve_collection_ticker) {
        this.mve_collection_ticker = mve_collection_ticker;
    }

    public String getPrimary_participant_key() {
        return primary_participant_key;
    }

    public void setPrimary_participant_key(String primary_participant_key) {
        this.primary_participant_key = primary_participant_key;
    }

    public String getPrice_level_structure() {
        return price_level_structure;
    }

    public void setPrice_level_structure(String price_level_structure) {
        this.price_level_structure = price_level_structure;
    }

    public Boolean getIs_provisional() {
        return is_provisional;
    }

    public void setIs_provisional(Boolean is_provisional) {
        this.is_provisional = is_provisional;
    }

    public Integer getExchange_index() {
        return exchange_index;
    }

    public void setExchange_index(Integer exchange_index) {
        this.exchange_index = exchange_index;
    }
}