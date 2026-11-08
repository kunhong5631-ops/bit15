package com.util;

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

/**
 * Signs Polymarket US API requests (https://docs.polymarket.us/api-reference/authentication):
 * X-PM-Signature = base64(Ed25519(timestamp + METHOD + path)), with timestamp in milliseconds.
 * The secret key from polymarket.us/developer is base64; its first 32 bytes are the Ed25519 seed.
 */
public class PolymarketUsSigner {
    private final Ed25519PrivateKeyParameters key;

    public PolymarketUsSigner(String base64SecretKey) {
        byte[] raw = Base64.getDecoder().decode(base64SecretKey.trim());
        if (raw.length < 32) {
            throw new IllegalArgumentException("Polymarket US secret key is " + raw.length + " bytes, expected at least 32");
        }
        this.key = new Ed25519PrivateKeyParameters(Arrays.copyOf(raw, 32), 0);
    }

    /** Base64 signature of timestamp + method + path (path without the query string). */
    public String sign(String timestamp, String method, String path) {
        byte[] message = (timestamp + method + path.split("\\?")[0]).getBytes(StandardCharsets.UTF_8);
        Ed25519Signer signer = new Ed25519Signer();
        signer.init(true, key);
        signer.update(message, 0, message.length);
        return Base64.getEncoder().encodeToString(signer.generateSignature());
    }

    /** The public key, for verifying signatures in tests. */
    public byte[] publicKey() {
        return key.generatePublicKey().getEncoded();
    }
}
