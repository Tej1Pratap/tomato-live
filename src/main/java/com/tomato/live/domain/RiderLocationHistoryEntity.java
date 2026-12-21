package com.tomato.live.domain;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "rider_location_history", indexes = {
        @Index(name = "idx_loc_hist_rider_time", columnList = "rider_id, recorded_at")
})
public class RiderLocationHistoryEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "rider_id", nullable = false, length = 64)
    private String riderId;

    @Column(nullable = false)
    private double lat;

    @Column(nullable = false)
    private double lng;

    @Column
    private Double heading;

    @Column(name = "speed_kmh")
    private Double speedKmh;

    @Column(name = "recorded_at", nullable = false)
    private Instant recordedAt;

    public RiderLocationHistoryEntity() {
    }

    public RiderLocationHistoryEntity(String riderId, double lat, double lng, Double heading, Double speedKmh, Instant recordedAt) {
        this.riderId = riderId;
        this.lat = lat;
        this.lng = lng;
        this.heading = heading;
        this.speedKmh = speedKmh;
        this.recordedAt = recordedAt;
    }

    public Long getId() { return id; }
    public String getRiderId() { return riderId; }
    public double getLat() { return lat; }
    public double getLng() { return lng; }
    public Double getHeading() { return heading; }
    public Double getSpeedKmh() { return speedKmh; }
    public Instant getRecordedAt() { return recordedAt; }
}
