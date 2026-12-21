package com.tomato.live.service;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface LocationStore {
    record RiderLocation(
            String riderId,
            double lat,
            double lng,
            Double heading,
            Double speedKmh,
            Instant lastSeenAt
    ) {}

    record NearbyRider(
            RiderLocation location,
            double distanceKm
    ) {}

    void updateLocation(String riderId, double lat, double lng, Double heading, Double speedKmh, Instant seenAt);

    Optional<RiderLocation> getLatest(String riderId);

    boolean isOnline(String riderId, Instant now);

    List<NearbyRider> findNearbyOnline(double lat, double lng, double radiusKm, Instant now);

    int countOnlineInCell(String cellKey, Instant now);

    int countOnlineTotal(Instant now);

    int evictStale(Instant now);
}
