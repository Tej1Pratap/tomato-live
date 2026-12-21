package com.tomato.live.service;

import com.tomato.live.domain.OrderEntity;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.repository.OrderRepository;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Bonus feature: Surge-aware zone demand/supply calculation.
 * Computes surge multiplier in [1.0, 2.0] per ~2.2km spatial cell.
 */
@Service
public class SurgeService {
    private final GeoService geoService;
    private final LocationStore locationStore;
    private final OrderRepository orderRepository;

    public SurgeService(GeoService geoService, LocationStore locationStore, OrderRepository orderRepository) {
        this.geoService = geoService;
        this.locationStore = locationStore;
        this.orderRepository = orderRepository;
    }

    public double computeSurgeMultiplier(double lat, double lng) {
        String cell = geoService.cellKey(lat, lng);
        Instant now = Instant.now();
        int onlineRiders = locationStore.countOnlineInCell(cell, now);
        // Include neighboring cells lightly so tiny cells don't spike artificially
        List<LocationStore.NearbyRider> nearby = locationStore.findNearbyOnline(lat, lng, 3.0, now);
        int supply = Math.max(onlineRiders, nearby.size());

        List<OrderEntity> waiting = orderRepository.findByStatusAndRiderIdIsNull(OrderStatus.READY);
        long demand = waiting.stream()
                .filter(o -> geoService.haversineKm(lat, lng, o.getPickupLat(), o.getPickupLng()) <= 3.0)
                .count();

        double ratio = demand / Math.max(1.0, supply);
        if (ratio <= 1.0) return 1.0;
        if (ratio <= 1.5) return 1.15;
        if (ratio <= 2.0) return 1.35;
        if (ratio <= 3.0) return 1.6;
        return 2.0;
    }

    public Map<String, Object> snapshot() {
        List<OrderEntity> waiting = orderRepository.findByStatusAndRiderIdIsNull(OrderStatus.READY);
        Map<String, Integer> demandByCell = new HashMap<>();
        for (OrderEntity o : waiting) {
            String cell = geoService.cellKey(o.getPickupLat(), o.getPickupLng());
            demandByCell.merge(cell, 1, Integer::sum);
        }
        Instant now = Instant.now();
        Map<String, Object> zones = new HashMap<>();
        for (var e : demandByCell.entrySet()) {
            int riders = locationStore.countOnlineInCell(e.getKey(), now);
            double ratio = e.getValue() / Math.max(1.0, riders);
            double mult = ratio <= 1.0 ? 1.0 : ratio <= 1.5 ? 1.15 : ratio <= 2.0 ? 1.35 : ratio <= 3.0 ? 1.6 : 2.0;
            zones.put(e.getKey(), Map.of(
                    "waiting_orders", e.getValue(),
                    "online_riders", riders,
                    "surge_multiplier", mult
            ));
        }
        return zones;
    }
}
