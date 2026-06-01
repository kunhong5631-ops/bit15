package com.util;

import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import com.model.kalshi.KalshiAuthHeader;

import jakarta.annotation.PostConstruct;
import java.io.FileReader;
import java.security.PrivateKey;
import java.security.Security;
import java.security.Signature;
import java.util.Base64;

@Component
public class KalshiSigner {

//    @Value("${betting.privateKeyPath}")
//    private String privateKeyPath;

    @Value("${betting.demoPrivateKeyPath}")
    private String bettingDemoPrivateKeyPath;

    private PrivateKey privateKey;

    @PostConstruct
    public void init() throws Exception {
        // Register BouncyCastle as a security provider
        Security.addProvider(new BouncyCastleProvider());

        PEMParser pemParser = new PEMParser(new FileReader(bettingDemoPrivateKeyPath));
        JcaPEMKeyConverter converter = new JcaPEMKeyConverter().setProvider("BC");
        Object obj = pemParser.readObject();
        pemParser.close();

        if (obj instanceof PEMKeyPair) {
            privateKey = converter.getKeyPair((PEMKeyPair) obj).getPrivate();
        } else if (obj instanceof org.bouncycastle.asn1.pkcs.PrivateKeyInfo) {
            privateKey = converter.getPrivateKey((org.bouncycastle.asn1.pkcs.PrivateKeyInfo) obj);
        } else {
            throw new RuntimeException("Could not load private key from: " + bettingDemoPrivateKeyPath);
        }
    }

    public String sign(String timestamp, String method, String path) throws Exception {
        String cleanPath = path.split("\\?")[0];
        String message = timestamp + method + cleanPath;

        Signature signer = Signature.getInstance("SHA256withRSA/PSS", "BC"); // <-- specify BC provider
        signer.setParameter(new java.security.spec.PSSParameterSpec(
                "SHA-256",
                "MGF1",
                new java.security.spec.MGF1ParameterSpec("SHA-256"),
                32,
                1
        ));

        signer.initSign(privateKey);
        signer.update(message.getBytes(java.nio.charset.StandardCharsets.UTF_8));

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