package com.tomato.live.service;

import com.tomato.live.config.AppProperties;
import com.tomato.live.domain.RiderLocationHistoryEntity;
import com.tomato.live.repository.RiderLocationHistoryRepository;
import com.tomato.live.repository.RiderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * High-throughput O(1) spatial hash-grid location store with write-behind batch persistence.
 *
 * Production swap path: implement LocationStore backed by Redis GEO (GEOADD/GEOSEARCH)
 * + a sorted set (ZADD riders:last_seen <epoch> <riderId>) for O(log N) offline eviction.
 */
@Service
public class InMemoryGeoGridLocationStore implements LocationStore {
    private static final Logger log = LoggerFactory.getLogger(InMemoryGeoGridLocationStore.class);
    private static final double CELL_DEG = 0.02; // ~2.2km cells

    private final GeoService geoService;
    private final AppProperties properties;
    private final RiderRepository riderRepository;
    private final RiderLocationHistoryRepository historyRepository;

    private final ConcurrentHashMap<String, RiderLocation> latestByRider = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<String>> ridersByCell = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> cellByRider = new ConcurrentHashMap<>();

    // Write-behind buffers flushed periodically to the relational DB in batches
    private final ConcurrentHashMap<String, RiderLocation> dirtyLatest = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<RiderLocationHistoryEntity> pendingHistory = new ConcurrentLinkedQueue<>();

    public InMemoryGeoGridLocationStore(GeoService geoService,
                                        AppProperties properties,
                                        RiderRepository riderRepository,
                                        RiderLocationHistoryRepository historyRepository) {
        this.geoService = geoService;
        this.properties = properties;
        this.riderRepository = riderRepository;
        this.historyRepository = historyRepository;
    }

    @Override
    public void updateLocation(String riderId, double lat, double lng, Double heading, Double speedKmh, Instant seenAt) {
        RiderLocation loc = new RiderLocation(riderId, lat, lng, heading, speedKmh, seenAt);
        latestByRider.put(riderId, loc);

        String newCell = cellKey(lat, lng);
        String oldCell = cellByRider.put(riderId, newCell);
        if (oldCell != null && !oldCell.equals(newCell)) {
            Set<String> oldSet = ridersByCell.get(oldCell);
            if (oldSet != null) {
                oldSet.remove(riderId);
                if (oldSet.isEmpty()) {
                    ridersByCell.remove(oldCell, oldSet);
                }
            }
        }
        ridersByCell.computeIfAbsent(newCell, k -> ConcurrentHashMap.newKeySet()).add(riderId);

        dirtyLatest.put(riderId, loc);
        if (pendingHistory.size() < 50_000) {
            pendingHistory.offer(new RiderLocationHistoryEntity(riderId, lat, lng, heading, speedKmh, seenAt));
        }
    }

    @Override
    public Optional<RiderLocation> getLatest(String riderId) {
        return Optional.ofNullable(latestByRider.get(riderId));
    }

    @Override
    public boolean isOnline(String riderId, Instant now) {
        RiderLocation loc = latestByRider.get(riderId);
        if (loc == null) {
            return false;
        }
        return !loc.lastSeenAt().isBefore(now.minusSeconds(properties.riderOfflineSeconds()));
    }

    @Override
    public List<NearbyRider> findNearbyOnline(double lat, double lng, double radiusKm, Instant now) {
        Instant cutoff = now.minusSeconds(properties.riderOfflineSeconds());
        int latBucket = (int) Math.floor(lat / CELL_DEG);
        int lngBucket = (int) Math.floor(lng / CELL_DEG);

        double kmPerLatDeg = 111.32;
        double kmPerLngDeg = Math.max(10.0, 111.32 * Math.cos(Math.toRadians(lat)));
        int latSpan = Math.max(1, (int) Math.ceil(radiusKm / (CELL_DEG * kmPerLatDeg)) + 1);
        int lngSpan = Math.max(1, (int) Math.ceil(radiusKm / (CELL_DEG * kmPerLngDeg)) + 1);

        List<NearbyRider> results = new ArrayList<>();
        // Small radius: inspect neighboring grid cells. Huge radius: scan all active cells.
        if ((2L * latSpan + 1) * (2L * lngSpan + 1) > ridersByCell.size() * 2L + 25) {
            for (RiderLocation loc : latestByRider.values()) {
                if (loc.lastSeenAt().isBefore(cutoff)) continue;
                double d = geoService.haversineKm(lat, lng, loc.lat(), loc.lng());
                if (d <= radiusKm) {
                    results.add(new NearbyRider(loc, d));
                }
            }
        } else {
            for (int dLat = -latSpan; dLat <= latSpan; dLat++) {
                for (int dLng = -lngSpan; dLng <= lngSpan; dLng++) {
                    Set<String> cellRiders = ridersByCell.get((latBucket + dLat) + ":" + (lngBucket + dLng));
                    if (cellRiders == null || cellRiders.isEmpty()) continue;
                    for (String rid : cellRiders) {
                        RiderLocation loc = latestByRider.get(rid);
                        if (loc == null || loc.lastSeenAt().isBefore(cutoff)) continue;
                        double d = geoService.haversineKm(lat, lng, loc.lat(), loc.lng());
                        if (d <= radiusKm) {
                            results.add(new NearbyRider(loc, d));
                        }
                    }
                }
            }
        }
        results.sort(Comparator.comparingDouble(NearbyRider::distanceKm));
        return results;
    }

    @Override
    public int countOnlineInCell(String cellKey, Instant now) {
        Instant cutoff = now.minusSeconds(properties.riderOfflineSeconds());
        Set<String> cellRiders = ridersByCell.get(cellKey);
        if (cellRiders == null) return 0;
        int count = 0;
        for (String rid : cellRiders) {
            RiderLocation loc = latestByRider.get(rid);
            if (loc != null && !loc.lastSeenAt().isBefore(cutoff)) {
                count++;
            }
        }
        return count;
    }

    @Override
    public int countOnlineTotal(Instant now) {
        Instant cutoff = now.minusSeconds(properties.riderOfflineSeconds());
        int count = 0;
        for (RiderLocation loc : latestByRider.values()) {
            if (!loc.lastSeenAt().isBefore(cutoff)) {
                count++;
            }
        }
        return count;
    }

    @Override
    public int evictStale(Instant now) {
        Instant cutoff = now.minusSeconds(properties.riderOfflineSeconds());
        int evicted = 0;
        for (var entry : latestByRider.entrySet()) {
            if (entry.getValue().lastSeenAt().isBefore(cutoff)) {
                String rid = entry.getKey();
                if (latestByRider.remove(rid, entry.getValue())) {
                    String cell = cellByRider.remove(rid);
                    if (cell != null) {
                        Set<String> set = ridersByCell.get(cell);
                        if (set != null) {
                            set.remove(rid);
                        }
                    }
                    evicted++;
                }
            }
        }
        return evicted;
    }

    /** Periodic write-behind batch flush to database. */
    @Scheduled(fixedDelayString = "${tomato.location-flush-interval-ms:1000}")
    @Transactional
    public void flushToDatabase() {
        Instant now = Instant.now();
        if (!dirtyLatest.isEmpty()) {
            List<RiderLocation> snapshot = new ArrayList<>();
            for (String key : new ArrayList<>(dirtyLatest.keySet())) {
                RiderLocation loc = dirtyLatest.remove(key);
                if (loc != null) snapshot.add(loc);
            }
            for (RiderLocation loc : snapshot) {
                try {
                    riderRepository.updateLocation(
                            loc.riderId(), loc.lat(), loc.lng(), loc.heading(), loc.speedKmh(), loc.lastSeenAt(), now);
                } catch (Exception ex) {
                    log.debug("Location flush skipped for {}: {}", loc.riderId(), ex.getMessage());
                }
            }
        }

        if (!pendingHistory.isEmpty()) {
            List<RiderLocationHistoryEntity> batch = new ArrayList<>(500);
            RiderLocationHistoryEntity item;
            while (batch.size() < 500 && (item = pendingHistory.poll()) != null) {
                batch.add(item);
            }
            if (!batch.isEmpty()) {
                try {
                    historyRepository.saveAll(batch);
                } catch (Exception ex) {
                    log.debug("Location history batch flush error: {}", ex.getMessage());
                }
            }
        }
    }

    /** Periodic 60-second offline detection sweep. */
    @Scheduled(fixedDelayString = "${tomato.rider-sweep-interval-ms:5000}")
    @Transactional
    public void sweepOfflineRiders() {
        Instant now = Instant.now();
        int evicted = evictStale(now);
        int dbMarked = riderRepository.markStaleRidersOffline(
                now.minusSeconds(properties.riderOfflineSeconds()), now);
        if (evicted > 0 || dbMarked > 0) {
            log.info("Offline sweep: evicted {} from geo-grid, marked {} offline in DB", evicted, dbMarked);
        }
    }

    private String cellKey(double lat, double lng) {
        return geoService.cellKey(lat, lng);
    }

    public int pendingFlushCount() {
        return dirtyLatest.size() + pendingHistory.size();
    }
}
