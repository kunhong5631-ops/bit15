package com.model.polymarket;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;

/** Polymarket US money/price amount, e.g. {"value":"0.0700","currency":"USD"}. */
@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class PmAmount {
    private String value;
    private String currency;

    /** The value as a number, or null if missing. */
    public BigDecimal decimal() {
        return value == null || value.isBlank() ? null : new BigDecimal(value);
    }
}
