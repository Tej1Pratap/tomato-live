package com.tomato.live.web;

import com.tomato.live.service.PaymentWebhookService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/payments")
@Tag(name = "Payments", description = "Signed HMAC-SHA256 payment webhook ingestion")
public class PaymentController {
    private final PaymentWebhookService webhookService;

    public PaymentController(PaymentWebhookService webhookService) {
        this.webhookService = webhookService;
    }

    @PostMapping("/webhook")
    @Operation(summary = "Process signed payment webhook event idempotently")
    public Map<String, Object> webhook(
            @RequestBody byte[] rawBody,
            @Parameter(description = "t=<unix_seconds>,v1=<hex HMAC-SHA256(secret, '<t>.<raw body>')>")
            @RequestHeader(value = "X-Signature", required = false) String signature) {
        return webhookService.processWebhook(rawBody, signature);
    }
}
