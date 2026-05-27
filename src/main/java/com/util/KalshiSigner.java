package com.util;

import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import com.model.kalshi.KalshiAuthHeader;

import jakarta.annotation.PostConstruct;
import java.io.FileReader;
import java.security.PrivateKey;
import java.security.Signature;
import java.util.Base64;

@Component
public class KalshiSigner {

    @Value("${betting.privateKeyPath}")
    private String privateKeyPath;

    private PrivateKey privateKey;

    @PostConstruct
    public void init() throws Exception {
        // Load .pem private key file
        PEMParser pemParser = new PEMParser(new FileReader(privateKeyPath));
        JcaPEMKeyConverter converter = new JcaPEMKeyConverter();
        Object obj = pemParser.readObject();
        pemParser.close();

        if (obj instanceof PEMKeyPair) {
            privateKey = converter.getKeyPair((PEMKeyPair) obj).getPrivate();
        } else {
            throw new RuntimeException("Could not load private key from: " + privateKeyPath);
        }
    }

    public String sign(String timestamp, String method, String path) throws Exception {
        // Strip query params from path
        String cleanPath = path.split("\\?")[0];

        // Concatenate: timestamp + METHOD + path
        String message = timestamp + method + cleanPath;

        // Sign with RSA-PSS SHA256
        Signature signer = Signature.getInstance("SHA256withRSA/PSS");
        signer.initSign(privateKey);
        signer.update(message.getBytes());

        return Base64.getEncoder().encodeToString(signer.sign());
    }

    public KalshiAuthHeader generateAuthHeader(String apiKeyId, String method, String path) throws Exception {
        // Generate timestamp in milliseconds
        String timestamp = String.valueOf(System.currentTimeMillis());

        // Sign the request
        String signature = sign(timestamp, method, path);

        // Build and return the auth header object
        return new KalshiAuthHeader(apiKeyId, signature, timestamp);
    }
}