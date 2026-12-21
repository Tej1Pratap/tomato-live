package com.tomato.live.domain;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "dispatch_offers",
        uniqueConstraints = {
                // Portable DB-level guarantee: at most ONE active PENDING offer per order across H2/PostgreSQL/MySQL.
                // Set to orderId while PENDING; cleared to null on ACCEPTED/REJECTED/EXPIRED/CANCELLED.
                @UniqueConstraint(name = "uk_offers_one_active_per_order", columnNames = {"active_order_key"})
        },
        indexes = {
                @Index(name = "idx_offers_rider_status", columnList = "rider_id, status, expires_at"),
                @Index(name = "idx_offers_status_expires", columnList = "status, expires_at"),
                @Index(name = "idx_offers_order", columnList = "order_id, rider_id")
        })
public class DispatchOfferEntity {
    @Id
    @Column(name = "offer_id", length = 64)
    private String offerId;

    @Column(name = "order_id", nullable = false, length = 64)
    private String orderId;

    @Column(name = "active_order_key", length = 64)
    private String activeOrderKey;

    @Column(name = "rider_id", nullable = false, length = 64)
    private String riderId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private OfferStatus status;

    @Column(name = "attempt_number", nullable = false)
    private int attemptNumber;

    @Column(name = "distance_km", nullable = false)
    private double distanceKm;

    @Column(name = "surge_multiplier", nullable = false)
    private double surgeMultiplier;

    @Column(nullable = false)
    private boolean batched;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "responded_at")
    private Instant respondedAt;

    public DispatchOfferEntity() {
    }

    public String getOfferId() { return offerId; }
    public void setOfferId(String offerId) { this.offerId = offerId; }
    public String getOrderId() { return orderId; }
    public void setOrderId(String orderId) { this.orderId = orderId; }
    public String getActiveOrderKey() { return activeOrderKey; }
    public void setActiveOrderKey(String activeOrderKey) { this.activeOrderKey = activeOrderKey; }
    public String getRiderId() { return riderId; }
    public void setRiderId(String riderId) { this.riderId = riderId; }
    public OfferStatus getStatus() { return status; }
    public void setStatus(OfferStatus status) { this.status = status; }
    public int getAttemptNumber() { return attemptNumber; }
    public void setAttemptNumber(int attemptNumber) { this.attemptNumber = attemptNumber; }
    public double getDistanceKm() { return distanceKm; }
    public void setDistanceKm(double distanceKm) { this.distanceKm = distanceKm; }
    public double getSurgeMultiplier() { return surgeMultiplier; }
    public void setSurgeMultiplier(double surgeMultiplier) { this.surgeMultiplier = surgeMultiplier; }
    public boolean isBatched() { return batched; }
    public void setBatched(boolean batched) { this.batched = batched; }
    public Instant getExpiresAt() { return expiresAt; }
    public void setExpiresAt(Instant expiresAt) { this.expiresAt = expiresAt; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getRespondedAt() { return respondedAt; }
    public void setRespondedAt(Instant respondedAt) { this.respondedAt = respondedAt; }
}
