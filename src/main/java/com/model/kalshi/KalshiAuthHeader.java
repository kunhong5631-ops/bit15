package com.model.kalshi;

import lombok.*;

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
