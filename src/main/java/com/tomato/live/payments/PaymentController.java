package com.tomato.live.payments;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.util.StreamUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;

@RestController
@RequestMapping("/api/payments")
@Tag(name = "Payments")
public class PaymentController {
    private final WebhookVerifier verifier;
    private final PaymentService paymentService;

    public PaymentController(WebhookVerifier verifier, PaymentService paymentService) {
        this.verifier = verifier;
        this.paymentService = paymentService;
    }

    @PostMapping("/webhook")
    @SecurityRequirements // Authenticated by X-Signature HMAC, not JWT
    @Operation(summary = "Signed payment webhook (raw-body HMAC-SHA256 + replay check + idempotency)")
    public Map<String, Object> webhook(
            @Parameter(description = "t=<unix_seconds>,v1=<hex HMAC-SHA256(secret, '<t>.<raw body>')>")
            @RequestHeader(value = "X-Signature", required = false) String signature,
            HttpServletRequest request
    ) throws IOException {
        // Read exact unmodified raw bytes BEFORE any JSON parsing
        byte[] rawBody = StreamUtils.copyToByteArray(request.getInputStream());
        verifier.verify(signature, rawBody);
        return paymentService.processWebhook(rawBody);
    }
}
