package com.tomato.live.domain;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "riders", indexes = {
        @Index(name = "idx_riders_online_seen", columnList = "is_online, last_seen_at")
})
public class RiderEntity {
    @Id
    @Column(length = 64)
    private String id;

    @Column(nullable = false)
    private int capacity;

    @Column(name = "active_order_count", nullable = false)
    private int activeOrderCount;

    @Column(name = "is_online", nullable = false)
    private boolean online;

    @Column(name = "last_lat")
    private Double lastLat;

    @Column(name = "last_lng")
    private Double lastLng;

    @Column
    private Double heading;

    @Column(name = "speed_kmh")
    private Double speedKmh;

    @Column(name = "last_seen_at")
    private Instant lastSeenAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public RiderEntity() {
    }

    public RiderEntity(String id, int capacity, boolean online, Double lastLat, Double lastLng, Instant lastSeenAt) {
        this.id = id;
        this.capacity = capacity;
        this.activeOrderCount = 0;
        this.online = online;
        this.lastLat = lastLat;
        this.lastLng = lastLng;
        this.speedKmh = 24.0;
        this.lastSeenAt = lastSeenAt;
        this.updatedAt = Instant.now();
    }

    public String getId() { return id; }
    public int getCapacity() { return capacity; }
    public void setCapacity(int capacity) { this.capacity = capacity; }
    public int getActiveOrderCount() { return activeOrderCount; }
    public void setActiveOrderCount(int activeOrderCount) { this.activeOrderCount = activeOrderCount; }
    public boolean isOnline() { return online; }
    public void setOnline(boolean online) { this.online = online; }
    public Double getLastLat() { return lastLat; }
    public void setLastLat(Double lastLat) { this.lastLat = lastLat; }
    public Double getLastLng() { return lastLng; }
    public void setLastLng(Double lastLng) { this.lastLng = lastLng; }
    public Double getHeading() { return heading; }
    public void setHeading(Double heading) { this.heading = heading; }
    public Double getSpeedKmh() { return speedKmh; }
    public void setSpeedKmh(Double speedKmh) { this.speedKmh = speedKmh; }
    public Instant getLastSeenAt() { return lastSeenAt; }
    public void setLastSeenAt(Instant lastSeenAt) { this.lastSeenAt = lastSeenAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
