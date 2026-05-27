package com.model.kalshi;

public class KalshiAuthHeader {

    private String KALSHI_ACCESS_KEY;

    private String KALSHI_ACCESS_SIGNATURE;

    private String KALSHI_ACCESS_TIMESTAMP;

    public KalshiAuthHeader(String apiKeyId, String signature, String timestamp) {
    }


    public void setKALSHI_ACCESS_KEY(String KALSHI_ACCESS_KEY) {
        this.KALSHI_ACCESS_KEY = KALSHI_ACCESS_KEY;
    }
    public void setKALSHI_ACCESS_SIGNATURE(String KALSHI_ACCESS_SIGNATURE) {
        this.KALSHI_ACCESS_SIGNATURE = KALSHI_ACCESS_SIGNATURE;
    }
    public void setKALSHI_ACCESS_TIMESTAMP(String KALSHI_ACCESS_TIMESTAMP) {
        this.KALSHI_ACCESS_TIMESTAMP = KALSHI_ACCESS_TIMESTAMP;
    }
    public String getKALSHI_ACCESS_KEY() {
        return KALSHI_ACCESS_KEY;
    }
    public String getKALSHI_ACCESS_SIGNATURE() {
        return KALSHI_ACCESS_SIGNATURE;
    }
    public String getKALSHI_ACCESS_TIMESTAMP() {
        return KALSHI_ACCESS_TIMESTAMP;
    }
}
