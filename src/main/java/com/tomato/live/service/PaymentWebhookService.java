package com.tomato.live.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.config.AppProperties;
import com.tomato.live.domain.OrderEntity;
import com.tomato.live.domain.OrderEventEntity;
import com.tomato.live.domain.PaymentEventEntity;
import com.tomato.live.domain.PaymentStatus;
import com.tomato.live.error.ApiException;
import com.tomato.live.repository.OrderEventRepository;
import com.tomato.live.repository.OrderRepository;
import com.tomato.live.repository.PaymentEventRepository;
import com.tomato.live.web.dto.Dtos;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

@Service
public class PaymentWebhookService {
    private final AppProperties properties;
    private final ObjectMapper objectMapper;
    private final Validator validator;
    private final OrderRepository orderRepository;
    private final PaymentEventRepository paymentEventRepository;
    private final OrderEventRepository orderEventRepository;
    private final RealtimeHub realtimeHub;
    private final MetricsService metrics;

    public PaymentWebhookService(AppProperties properties,
                                 ObjectMapper objectMapper,
                                 Validator validator,
                                 OrderRepository orderRepository,
                                 PaymentEventRepository paymentEventRepository,
                                 OrderEventRepository orderEventRepository,
                                 RealtimeHub realtimeHub,
                                 MetricsService metrics) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.validator = validator;
        this.orderRepository = orderRepository;
        this.paymentEventRepository = paymentEventRepository;
        this.orderEventRepository = orderEventRepository;
        this.realtimeHub = realtimeHub;
        this.metrics = metrics;
    }

    /**
     * Header format: X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>
     */
    @Transactional
    public Map<String, Object> processWebhook(byte[] rawBody, String signatureHeader) {
        verifySignature(rawBody, signatureHeader);

        Dtos.PaymentWebhookPayload payload;
        try {
            payload = objectMapper.readValue(rawBody, Dtos.PaymentWebhookPayload.class);
        } catch (Exception ex) {
            metrics.webhookRejected.incrementAndGet();
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAYLOAD", "Malformed webhook JSON body");
        }

        Set<ConstraintViolation<Dtos.PaymentWebhookPayload>> violations = validator.validate(payload);
        if (!violations.isEmpty()) {
            metrics.webhookRejected.incrementAndGet();
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "VALIDATION_ERROR", "Invalid webhook payload fields");
        }

        String eventId = payload.id().trim();
        String orderId = payload.data().orderId().trim();
        BigDecimal amount = payload.data().amount();
        String payloadHash = sha256Hex(rawBody);

        // Idempotency check by event_id
        if (paymentEventRepository.existsById(eventId)) {
            metrics.webhookDuplicates.incrementAndGet();
            return Map.of(
                    "status", "already_processed",
                    "duplicate", true,
                    "event_id", eventId,
                    "order_id", orderId
            );
        }

        OrderEntity order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found: " + orderId));

        if (amount.subtract(order.getTotal()).abs().compareTo(new BigDecimal("0.01")) > 0) {
            metrics.webhookRejected.incrementAndGet();
            throw new ApiException(HttpStatus.BAD_REQUEST, "PAYMENT_AMOUNT_MISMATCH",
                    "Payment amount does not match order total",
                    Map.of("expected", order.getTotal(), "received", amount));
        }

        Instant now = Instant.now();
        try {
            paymentEventRepository.saveAndFlush(
                    new PaymentEventEntity(eventId, orderId, payload.type(), amount, payloadHash, now));
        } catch (DataIntegrityViolationException dive) {
            // Concurrent duplicate webhook event delivery
            metrics.webhookDuplicates.incrementAndGet();
            return Map.of(
                    "status", "already_processed",
                    "duplicate", true,
                    "event_id", eventId,
                    "order_id", orderId
            );
        }

        if ("payment.succeeded".equalsIgnoreCase(payload.type())) {
            order.setPaymentStatus(PaymentStatus.SUCCEEDED);
            order.setPaymentEventId(eventId);
            order.setUpdatedAt(now);
            orderRepository.save(order);
            orderEventRepository.save(new OrderEventEntity(
                    orderId, "PAYMENT_SUCCEEDED", "payment_webhook", "system",
                    "Payment succeeded (" + amount + "), event " + eventId, now
            ));
            realtimeHub.publishAfterCommit(orderId, "payment", Map.of(
                    "order_id", orderId,
                    "payment_status", PaymentStatus.SUCCEEDED.name(),
                    "event_id", eventId,
                    "amount", amount
            ));
        } else if ("payment.failed".equalsIgnoreCase(payload.type())) {
            order.setPaymentStatus(PaymentStatus.FAILED);
            order.setPaymentEventId(eventId);
            order.setUpdatedAt(now);
            orderRepository.save(order);
            orderEventRepository.save(new OrderEventEntity(
                    orderId, "PAYMENT_FAILED", "payment_webhook", "system",
                    "Payment failed, event " + eventId, now
            ));
            realtimeHub.publishAfterCommit(orderId, "payment", Map.of(
                    "order_id", orderId,
                    "payment_status", PaymentStatus.FAILED.name(),
                    "event_id", eventId,
                    "amount", amount
            ));
        }

        metrics.webhookAccepted.incrementAndGet();
        return Map.of(
                "status", "processed",
                "duplicate", false,
                "event_id", eventId,
                "order_id", orderId,
                "payment_status", order.getPaymentStatus().name()
        );
    }

    public void verifySignature(byte[] rawBody, String signatureHeader) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            metrics.webhookRejected.incrementAndGet();
            throw new ApiException(HttpStatus.UNAUTHORIZED, "MISSING_SIGNATURE", "Missing X-Signature header");
        }

        Map<String, String> parts = new HashMap<>();
        for (String token : signatureHeader.split(",")) {
            String[] kv = token.trim().split("=", 2);
            if (kv.length == 2) {
                parts.put(kv[0].trim(), kv[1].trim());
            }
        }

        String tsStr = parts.get("t");
        String sigHex = parts.get("v1");
        if (tsStr == null || sigHex == null || tsStr.isBlank() || sigHex.isBlank()) {
            metrics.webhookRejected.incrementAndGet();
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE_FORMAT",
                    "X-Signature must be t=<unix_seconds>,v1=<hex_hmac_sha256>");
        }

        long timestamp;
        try {
            timestamp = Long.parseLong(tsStr);
        } catch (NumberFormatException ex) {
            metrics.webhookRejected.incrementAndGet();
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE_TIMESTAMP", "Invalid signature timestamp");
        }

        long now = Instant.now().getEpochSecond();
        if (Math.abs(now - timestamp) > properties.webhookToleranceSeconds()) {
            metrics.webhookRejected.incrementAndGet();
            throw new ApiException(HttpStatus.UNAUTHORIZED, "STALE_WEBHOOK_TIMESTAMP",
                    "Webhook timestamp outside allowed tolerance window",
                    Map.of("tolerance_seconds", properties.webhookToleranceSeconds()));
        }

        byte[] expectedHex = computeSignatureHex(properties.paymentWebhookSecret(), tsStr, rawBody)
                .getBytes(StandardCharsets.UTF_8);
        byte[] providedHex = sigHex.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);

        if (!MessageDigest.isEqual(expectedHex, providedHex)) {
            metrics.webhookRejected.incrementAndGet();
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Webhook signature verification failed");
        }
    }

    public static String computeSignatureHex(String secret, String timestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(rawBody);
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 failed", e);
        }
    }

    private String sha256Hex(byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 failed", e);
        }
    }
}
