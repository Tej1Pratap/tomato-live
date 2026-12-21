package com.tomato.live.web.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class Dtos {
    private Dtos() {}

    public record LatLng(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng
    ) {}

    public record RegisterRequest(
            @NotBlank @Size(min = 2, max = 120) String name,
            @NotBlank @Email String email,
            @NotBlank @Size(min = 6, max = 100) String password,
            @NotBlank @Schema(example = "customer", allowableValues = {"customer", "restaurant", "rider", "admin"}) String role,
            @Valid LatLng location,
            @Min(1) @Max(10) Integer capacity
    ) {}

    public record LoginRequest(
            @NotBlank @Email String email,
            @NotBlank String password
    ) {}

    public record AuthResponse(
            String token,
            String id,
            String role,
            String name,
            String email
    ) {}

    public record OrderItemInput(
            @NotBlank @Size(max = 120) String name,
            @NotNull @Min(1) @Max(100) Integer quantity,
            @NotNull @DecimalMin("0.0") BigDecimal unitPrice
    ) {}

    public record CreateOrderRequest(
            @NotBlank String restaurantId,
            @NotEmpty @Valid List<OrderItemInput> items,
            @Valid LatLng dropoff,
            String customerId
    ) {}

    public record OrderStatusUpdateRequest(
            @NotBlank @Schema(example = "ACCEPTED", allowableValues = {"ACCEPTED", "READY", "PICKED_UP", "DELIVERED", "CANCELLED"}) String status,
            @Size(max = 255) String reason
    ) {}

    public record RiderLocationRequest(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng,
            @DecimalMin("0.0") @DecimalMax("360.0") Double heading,
            @DecimalMin("0.0") @DecimalMax("150.0") Double speedKmh,
            @DecimalMin("0.0") Double accuracyM,
            Instant timestamp
    ) {}

    public record EvalActorsRequest(
            @Min(0) @Max(500) Integer riders,
            @Min(0) @Max(200) Integer restaurants,
            @Min(0) @Max(500) Integer customers,
            @Valid LatLng near,
            @Min(1) @Max(10) Integer riderCapacity
    ) {}

    public record EvalRider(String id, String token, int capacity) {}
    public record EvalSimpleActor(String id, String token) {}

    public record EvalActorsResponse(
            List<EvalRider> riders,
            List<EvalSimpleActor> restaurants,
            List<EvalSimpleActor> customers
    ) {}

    public record RiderOfferView(
            String offerId,
            String orderId,
            String status,
            Instant expiresAt,
            double distanceKm,
            LatLng pickup,
            LatLng dropoff,
            double surgeMultiplier,
            boolean batched
    ) {}

    public record RiderOffersResponse(List<RiderOfferView> offers) {}

    public record OrderEventView(
            String eventType,
            String actorId,
            String actorRole,
            String message,
            Instant createdAt
    ) {}

    public record RiderSnapshot(
            String id,
            boolean online,
            Double lat,
            Double lng,
            Double heading,
            Double speedKmh,
            Instant lastSeenAt
    ) {}

    public record OrderResponse(
            String id,
            String status,
            BigDecimal total,
            String paymentStatus,
            String dispatchStatus,
            String customerId,
            String restaurantId,
            String riderId,
            List<OrderItemInput> items,
            LatLng pickup,
            LatLng dropoff,
            Double etaSeconds,
            Double etaMinutes,
            Double distanceRemainingKm,
            String leg,
            double surgeMultiplier,
            String batchId,
            String cancellationReason,
            RiderSnapshot rider,
            Instant createdAt,
            Instant acceptedAt,
            Instant readyAt,
            Instant assignedAt,
            Instant pickedUpAt,
            Instant deliveredAt,
            Instant cancelledAt,
            Instant updatedAt,
            List<OrderEventView> events
    ) {}

    public record PaymentWebhookPayload(
            @NotBlank String id,
            @NotBlank String type,
            @NotNull @Valid PaymentWebhookData data
    ) {}

    public record PaymentWebhookData(
            @NotBlank String orderId,
            @NotNull @DecimalMin("0.0") BigDecimal amount
    ) {}

    public record SupportAskRequest(
            String orderId,
            @NotBlank @Size(max = 1000) String question
    ) {}

    public record SupportToolCall(
            String tool,
            Map<String, Object> arguments,
            Object result
    ) {}

    public record DelayClassification(
            String category,
            String severity,
            String summary,
            Long ageSeconds
    ) {}

    public record SupportAskResponse(
            String orderId,
            String answer,
            String status,
            DelayClassification delayClassification,
            boolean grounded,
            String mode,
            List<SupportToolCall> toolCalls
    ) {}
}
