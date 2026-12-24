package com.tomato.live;

import com.tomato.live.common.ApiException;
import com.tomato.live.config.AppProperties;
import com.tomato.live.payments.WebhookVerifier;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class WebhookVerifierTest {

    private final AppProperties props = new AppProperties(
            "secret-secret-secret-secret-123456", 24, true,
            "whsec_aiopen_r2_test", 300, 30, 60, 15000,
            "", "gemini-2.5-flash", "gemini-3.5-flash-lite",
            false, false, true, true, "*"
    );
    private final WebhookVerifier verifier = new WebhookVerifier(props);

    @Test
    void acceptsValidSignedWebhook() {
        byte[] body = "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"abc\",\"amount\":100.00}}"
                .getBytes(StandardCharsets.UTF_8);
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String sig = "t=" + ts + ",v1=" + verifier.computeSignatureHex(ts, body);
        assertDoesNotThrow(() -> verifier.verify(sig, body));
    }

    @Test
    void rejectsForgedSignature() {
        byte[] body = "{\"id\":\"evt_1\"}".getBytes(StandardCharsets.UTF_8);
        String ts = String.valueOf(Instant.now().getEpochSecond());
        ApiException ex = assertThrows(ApiException.class,
                () -> verifier.verify("t=" + ts + ",v1=deadbeef", body));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        assertEquals("INVALID_SIGNATURE", ex.getCode());
    }

    @Test
    void rejectsTamperedRawBody() {
        byte[] signed = "{\"id\":\"evt_1\",\"amount\":100}".getBytes(StandardCharsets.UTF_8);
        byte[] tampered = "{\"id\":\"evt_1\",\"amount\":999}".getBytes(StandardCharsets.UTF_8);
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String sig = "t=" + ts + ",v1=" + verifier.computeSignatureHex(ts, signed);
        ApiException ex = assertThrows(ApiException.class, () -> verifier.verify(sig, tampered));
        assertEquals("INVALID_SIGNATURE", ex.getCode());
    }

    @Test
    void rejectsExpiredReplayTimestamp() {
        byte[] body = "{\"id\":\"evt_1\"}".getBytes(StandardCharsets.UTF_8);
        String oldTs = String.valueOf(Instant.now().getEpochSecond() - 600);
        String sig = "t=" + oldTs + ",v1=" + verifier.computeSignatureHex(oldTs, body);
        ApiException ex = assertThrows(ApiException.class, () -> verifier.verify(sig, body));
        assertEquals("WEBHOOK_REPLAY_EXPIRED", ex.getCode());
    }
}
