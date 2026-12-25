package com.util;

import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class PolymarketUsSignerTest {

    /** A made-up 64-byte secret (seed + public half), base64 like the developer portal hands out. */
    private static final String SECRET = Base64.getEncoder().encodeToString(new byte[64]);

    @Test
    void signsTimestampMethodAndPathWithTheSeed() {
        PolymarketUsSigner signer = new PolymarketUsSigner(SECRET);
        String sig = signer.sign("1700000000000", "POST", "/v1/orders");

        Ed25519Signer verifier = new Ed25519Signer();
        verifier.init(false, new Ed25519PublicKeyParameters(signer.publicKey(), 0));
        byte[] message = "1700000000000POST/v1/orders".getBytes(StandardCharsets.UTF_8);
        verifier.update(message, 0, message.length);
        assertTrue(verifier.verifySignature(Base64.getDecoder().decode(sig)));
    }

    @Test
    void queryStringIsNotSigned() {
        PolymarketUsSigner signer = new PolymarketUsSigner(SECRET);
        assertEquals(signer.sign("1", "GET", "/v1/orders/open"), signer.sign("1", "GET", "/v1/orders/open?x=1"));
    }

    @Test
    void rejectsAShortSecret() {
        String tooShort = Base64.getEncoder().encodeToString(new byte[16]);
        assertThrows(IllegalArgumentException.class, () -> new PolymarketUsSigner(tooShort));
    }
}
