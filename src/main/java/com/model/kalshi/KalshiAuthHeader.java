package com.model.kalshi;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Data
@AllArgsConstructor
@NoArgsConstructor
@Setter
@Getter
public class KalshiAuthHeader {

    private String accessKey;
    private String signature;
    private String timestamp;
}
