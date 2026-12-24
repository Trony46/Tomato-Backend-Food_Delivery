package com.tomato.live.payments;

import com.tomato.live.common.ApiException;
import com.tomato.live.config.AppProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;

/**
 * Verifies X-Signature header of format: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>
 * Protects against forgery (constant-time HMAC compare) and replay attacks (300s timestamp window).
 */
@Component
public class WebhookVerifier {
    private static final String HMAC_ALGO = "HmacSHA256";
    private final byte[] secretBytes;
    private final long toleranceSeconds;

    public WebhookVerifier(AppProperties props) {
        String secret = props.paymentWebhookSecret();
        this.secretBytes = (secret != null ? secret : "").getBytes(StandardCharsets.UTF_8);
        this.toleranceSeconds = props.webhookToleranceSeconds() > 0 ? props.webhookToleranceSeconds() : 300;
    }

    public void verify(String signatureHeader, byte[] rawBody) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "MISSING_SIGNATURE", "Missing X-Signature header");
        }

        String timestampStr = null;
        String v1Hex = null;
        for (String part : signatureHeader.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) continue;
            if ("t".equals(kv[0].trim())) {
                timestampStr = kv[1].trim();
            } else if ("v1".equals(kv[0].trim())) {
                v1Hex = kv[1].trim().toLowerCase();
            }
        }

        if (timestampStr == null || v1Hex == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE_FORMAT",
                    "X-Signature must be formatted as t=<unix>,v1=<hex>");
        }

        long timestamp;
        try {
            timestamp = Long.parseLong(timestampStr);
        } catch (NumberFormatException ex) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE_TIMESTAMP", "Invalid timestamp in X-Signature");
        }

        long nowUnix = Instant.now().getEpochSecond();
        if (Math.abs(nowUnix - timestamp) > toleranceSeconds) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "WEBHOOK_REPLAY_EXPIRED",
                    "Webhook timestamp outside allowed " + toleranceSeconds + "s tolerance window");
        }

        byte[] expectedHex = computeSignatureHex(timestampStr, rawBody).getBytes(StandardCharsets.UTF_8);
        byte[] providedHex = v1Hex.getBytes(StandardCharsets.UTF_8);

        // Constant-time comparison prevents timing side-channel attacks
        if (!MessageDigest.isEqual(expectedHex, providedHex)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Webhook signature verification failed");
        }
    }

    public String computeSignatureHex(String timestampStr, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGO);
            mac.init(new SecretKeySpec(secretBytes, HMAC_ALGO));
            mac.update((timestampStr + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(rawBody);
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to compute HMAC-SHA256", ex);
        }
    }
}
