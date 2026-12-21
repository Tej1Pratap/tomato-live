package com.tomato.live.domain;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "order_events", indexes = {
        @Index(name = "idx_order_events_order", columnList = "order_id, created_at")
})
public class OrderEventEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "order_id", nullable = false, length = 64)
    private String orderId;

    @Column(name = "event_type", nullable = false, length = 40)
    private String eventType;

    @Column(name = "actor_id", length = 64)
    private String actorId;

    @Column(name = "actor_role", length = 20)
    private String actorRole;

    @Column(length = 500)
    private String message;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public OrderEventEntity() {
    }

    public OrderEventEntity(String orderId, String eventType, String actorId, String actorRole, String message, Instant createdAt) {
        this.orderId = orderId;
        this.eventType = eventType;
        this.actorId = actorId;
        this.actorRole = actorRole;
        this.message = message;
        this.createdAt = createdAt;
    }

    public Long getId() { return id; }
    public String getOrderId() { return orderId; }
    public String getEventType() { return eventType; }
    public String getActorId() { return actorId; }
    public String getActorRole() { return actorRole; }
    public String getMessage() { return message; }
    public Instant getCreatedAt() { return createdAt; }
}
