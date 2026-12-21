package com.tomato.live.domain;

import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.Instant;

@Entity
@Table(name = "payment_events", indexes = {
        @Index(name = "idx_payment_events_order", columnList = "order_id")
})
public class PaymentEventEntity {
    @Id
    @Column(name = "event_id", length = 128)
    private String eventId;

    @Column(name = "order_id", nullable = false, length = 64)
    private String orderId;

    @Column(name = "event_type", nullable = false, length = 60)
    private String eventType;

    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal amount;

    @Column(name = "payload_hash", nullable = false, length = 64)
    private String payloadHash;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public PaymentEventEntity() {
    }

    public PaymentEventEntity(String eventId, String orderId, String eventType, BigDecimal amount, String payloadHash, Instant createdAt) {
        this.eventId = eventId;
        this.orderId = orderId;
        this.eventType = eventType;
        this.amount = amount;
        this.payloadHash = payloadHash;
        this.createdAt = createdAt;
    }

    public String getEventId() { return eventId; }
    public String getOrderId() { return orderId; }
    public String getEventType() { return eventType; }
    public BigDecimal getAmount() { return amount; }
    public String getPayloadHash() { return payloadHash; }
    public Instant getCreatedAt() { return createdAt; }
}
