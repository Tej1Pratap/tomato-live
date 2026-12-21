package com.tomato.live.service;

import com.tomato.live.domain.OrderEntity;
import com.tomato.live.domain.OrderStatus;
import org.springframework.stereotype.Service;

@Service
public class GeoService {
    private static final double EARTH_RADIUS_KM = 6371.0;
    private static final double ROAD_DETOUR_FACTOR = 1.3;
    private static final double DEFAULT_SPEED_KMH = 24.0;
    private static final double MIN_MOVING_SPEED_KMH = 12.0;
    private static final double MAX_CITY_SPEED_KMH = 45.0;

    public double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return EARTH_RADIUS_KM * c;
    }

    public double roadDistanceKm(double lat1, double lng1, double lat2, double lng2) {
        return haversineKm(lat1, lng1, lat2, lng2) * ROAD_DETOUR_FACTOR;
    }

    public double effectiveSpeedKmh(Double reportedSpeedKmh) {
        if (reportedSpeedKmh == null || reportedSpeedKmh <= 2.0) {
            return DEFAULT_SPEED_KMH;
        }
        return Math.max(MIN_MOVING_SPEED_KMH, Math.min(MAX_CITY_SPEED_KMH, reportedSpeedKmh));
    }

    public EtaEstimate estimateOrderEta(OrderEntity order, LocationStore.RiderLocation riderLoc) {
        OrderStatus st = order.getStatus();
        if (st == OrderStatus.DELIVERED || st == OrderStatus.CANCELLED) {
            return new EtaEstimate(0.0, 0.0, 0.0, "completed");
        }

        double pickupToDropKm = roadDistanceKm(
                order.getPickupLat(), order.getPickupLng(),
                order.getDropoffLat(), order.getDropoffLng()
        );

        double speedKmh = riderLoc != null ? effectiveSpeedKmh(riderLoc.speedKmh()) : DEFAULT_SPEED_KMH;

        if (st == OrderStatus.PLACED) {
            double travelSec = (pickupToDropKm / speedKmh) * 3600.0;
            double totalSec = 780.0 + travelSec + 180.0; // ~13m kitchen prep + ~3m rider pickup + transit
            return new EtaEstimate(round1(totalSec), round1(totalSec / 60.0), round2(pickupToDropKm), "awaiting_acceptance");
        }

        if (st == OrderStatus.ACCEPTED) {
            double travelSec = (pickupToDropKm / speedKmh) * 3600.0;
            double totalSec = 600.0 + travelSec + 150.0; // ~10m remaining prep + pickup + transit
            return new EtaEstimate(round1(totalSec), round1(totalSec / 60.0), round2(pickupToDropKm), "preparing");
        }

        if (st == OrderStatus.READY) {
            if (riderLoc != null && order.getRiderId() != null) {
                double riderToPickupKm = roadDistanceKm(
                        riderLoc.lat(), riderLoc.lng(),
                        order.getPickupLat(), order.getPickupLng()
                );
                double totalDist = riderToPickupKm + pickupToDropKm;
                double totalSec = ((riderToPickupKm + pickupToDropKm) / speedKmh) * 3600.0 + 120.0;
                return new EtaEstimate(round1(totalSec), round1(totalSec / 60.0), round2(totalDist), "to_pickup");
            }
            double totalSec = (pickupToDropKm / speedKmh) * 3600.0 + 240.0; // ~4m dispatch/pickup estimate
            return new EtaEstimate(round1(totalSec), round1(totalSec / 60.0), round2(pickupToDropKm), "finding_rider");
        }

        // PICKED_UP
        double remainingKm = riderLoc != null
                ? roadDistanceKm(riderLoc.lat(), riderLoc.lng(), order.getDropoffLat(), order.getDropoffLng())
                : pickupToDropKm;
        double sec = (remainingKm / speedKmh) * 3600.0 + 45.0;
        return new EtaEstimate(round1(sec), round1(sec / 60.0), round2(remainingKm), "to_dropoff");
    }

    /** Spatial grid cell key (~2.2km resolution at equator). */
    public String cellKey(double lat, double lng) {
        int latBucket = (int) Math.floor(lat / 0.02);
        int lngBucket = (int) Math.floor(lng / 0.02);
        return latBucket + ":" + lngBucket;
    }

    private double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    public record EtaEstimate(double etaSeconds, double etaMinutes, double distanceRemainingKm, String leg) {}
}
