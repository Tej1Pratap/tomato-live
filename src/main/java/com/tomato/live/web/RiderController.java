package com.tomato.live.web;

import com.tomato.live.domain.*;
import com.tomato.live.error.ApiException;
import com.tomato.live.repository.DispatchOfferRepository;
import com.tomato.live.repository.OrderRepository;
import com.tomato.live.repository.RiderRepository;
import com.tomato.live.security.ActorPrincipal;
import com.tomato.live.service.*;
import com.tomato.live.web.dto.Dtos;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/api/riders")
@Tag(name = "Riders", description = "Location ingestion, offer polling, and atomic offer acceptance")
public class RiderController {
    private final RiderRepository riderRepository;
    private final DispatchOfferRepository offerRepository;
    private final OrderRepository orderRepository;
    private final LocationStore locationStore;
    private final GeoService geoService;
    private final OfferService offerService;
    private final RealtimeHub realtimeHub;
    private final MetricsService metrics;

    public RiderController(RiderRepository riderRepository,
                           DispatchOfferRepository offerRepository,
                           OrderRepository orderRepository,
                           LocationStore locationStore,
                           GeoService geoService,
                           OfferService offerService,
                           RealtimeHub realtimeHub,
                           MetricsService metrics) {
        this.riderRepository = riderRepository;
        this.offerRepository = offerRepository;
        this.orderRepository = orderRepository;
        this.locationStore = locationStore;
        this.geoService = geoService;
        this.offerService = offerService;
        this.realtimeHub = realtimeHub;
        this.metrics = metrics;
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get rider state, capacity, online status, and last location")
    public Map<String, Object> getRider(@PathVariable String id,
                                        @AuthenticationPrincipal ActorPrincipal principal) {
        if (!principal.isAdmin() && !principal.id().equals(id)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot view another rider's profile");
        }
        RiderEntity rider = riderRepository.findById(id)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found"));
        Instant now = Instant.now();
        LocationStore.RiderLocation loc = locationStore.getLatest(id).orElse(null);
        boolean online = locationStore.isOnline(id, now);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("id", rider.getId());
        res.put("capacity", rider.getCapacity());
        res.put("active_order_count", rider.getActiveOrderCount());
        res.put("online", online);
        res.put("lat", loc != null ? loc.lat() : rider.getLastLat());
        res.put("lng", loc != null ? loc.lng() : rider.getLastLng());
        res.put("heading", loc != null ? loc.heading() : rider.getHeading());
        res.put("speed_kmh", loc != null ? loc.speedKmh() : rider.getSpeedKmh());
        res.put("last_seen_at", loc != null ? loc.lastSeenAt() : rider.getLastSeenAt());
        return res;
    }

    @PostMapping("/{id}/location")
    @Operation(summary = "Ingest high-frequency rider GPS ping (every ~5s) and stream updated ETAs to subscribers")
    public Map<String, Object> updateLocation(@PathVariable String id,
                                              @Valid @RequestBody Dtos.RiderLocationRequest req,
                                              @AuthenticationPrincipal ActorPrincipal principal) {
        if (!principal.isAdmin() && !principal.id().equals(id)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot update location for another rider");
        }
        RiderEntity rider = riderRepository.findById(id)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider not found"));

        Instant seenAt = req.timestamp() != null ? req.timestamp() : Instant.now();
        // Guard against future timestamps skewing the 60s offline clock
        Instant now = Instant.now();
        if (seenAt.isAfter(now.plusSeconds(10))) {
            seenAt = now;
        }
        boolean wasOnline = locationStore.isOnline(id, now);
        double speed = req.speedKmh() != null ? req.speedKmh() : 24.0;
        double heading = req.heading() != null ? req.heading() : 0.0;

        // O(1) spatial hash-grid update + write-behind batch persistence
        locationStore.updateLocation(id, req.lat(), req.lng(), heading, speed, seenAt);
        metrics.locationPings.incrementAndGet();

        // If rider just transitioned offline -> online, flip DB immediately so dispatch sees them right away
        if (!wasOnline && !rider.isOnline()) {
            rider.setOnline(true);
            rider.setLastLat(req.lat());
            rider.setLastLng(req.lng());
            rider.setLastSeenAt(seenAt);
            rider.setUpdatedAt(now);
            riderRepository.save(rider);
        }

        LocationStore.RiderLocation loc = new LocationStore.RiderLocation(id, req.lat(), req.lng(), heading, speed, seenAt);

        // Stream live location + recalculated ETA to every active order assigned to this rider
        List<OrderEntity> activeOrders = orderRepository.findByRiderIdAndStatusIn(
                id, List.of(OrderStatus.READY, OrderStatus.PICKED_UP));
        for (OrderEntity order : activeOrders) {
            GeoService.EtaEstimate eta = geoService.estimateOrderEta(order, loc);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("order_id", order.getId());
            payload.put("status", order.getStatus().name());
            payload.put("rider", Map.of(
                    "id", id,
                    "lat", req.lat(),
                    "lng", req.lng(),
                    "heading", heading,
                    "speed_kmh", speed,
                    "last_seen_at", seenAt
            ));
            payload.put("eta_seconds", eta.etaSeconds());
            payload.put("eta_minutes", eta.etaMinutes());
            payload.put("distance_remaining_km", eta.distanceRemainingKm());
            payload.put("leg", eta.leg());
            realtimeHub.publish(order.getId(), "location", payload);
        }

        return Map.of(
                "rider_id", id,
                "lat", req.lat(),
                "lng", req.lng(),
                "online", locationStore.isOnline(id, now),
                "active_orders_notified", activeOrders.size(),
                "recorded_at", seenAt
        );
    }

    @GetMapping("/{id}/offers")
    @Operation(summary = "List active pending dispatch offers for this rider")
    public Dtos.RiderOffersResponse getOffers(@PathVariable String id,
                                              @AuthenticationPrincipal ActorPrincipal principal) {
        if (!principal.isAdmin() && !principal.id().equals(id)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot view offers for another rider");
        }
        Instant now = Instant.now();
        List<DispatchOfferEntity> offers = offerRepository.findActiveOffersForRider(id, OfferStatus.PENDING, now);
        List<Dtos.RiderOfferView> views = new ArrayList<>();
        for (DispatchOfferEntity offer : offers) {
            OrderEntity order = orderRepository.findById(offer.getOrderId()).orElse(null);
            if (order == null || order.getStatus() != OrderStatus.READY || order.getRiderId() != null) {
                continue;
            }
            views.add(new Dtos.RiderOfferView(
                    offer.getOfferId(),
                    offer.getOrderId(),
                    offer.getStatus().name(),
                    offer.getExpiresAt(),
                    offer.getDistanceKm(),
                    new Dtos.LatLng(order.getPickupLat(), order.getPickupLng()),
                    new Dtos.LatLng(order.getDropoffLat(), order.getDropoffLng()),
                    offer.getSurgeMultiplier(),
                    offer.isBatched()
            ));
        }
        return new Dtos.RiderOffersResponse(views);
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    @Operation(summary = "Atomically accept a dispatch offer (guards against double assignment, capacity overflow, and expiry)")
    public Map<String, Object> acceptOffer(@PathVariable String id,
                                           @PathVariable String offerId,
                                           @AuthenticationPrincipal ActorPrincipal principal) {
        return offerService.acceptOffer(id, offerId, principal);
    }

    @PostMapping("/{id}/offers/{offerId}/reject")
    @Operation(summary = "Decline a dispatch offer and immediately escalate the order to the next nearest rider")
    public Map<String, Object> rejectOffer(@PathVariable String id,
                                           @PathVariable String offerId,
                                           @AuthenticationPrincipal ActorPrincipal principal) {
        return offerService.rejectOffer(id, offerId, principal);
    }
}
