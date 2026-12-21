package com.tomato.live.web;

import com.tomato.live.domain.OfferStatus;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.repository.DispatchOfferRepository;
import com.tomato.live.repository.OrderRepository;
import com.tomato.live.service.*;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@Tag(name = "System", description = "Health checks and live operational metrics")
public class HealthController {
    private final MetricsService metrics;
    private final DispatchQueue dispatchQueue;
    private final LocationStore locationStore;
    private final RealtimeHub realtimeHub;
    private final SurgeService surgeService;
    private final OrderRepository orderRepository;
    private final DispatchOfferRepository offerRepository;

    public HealthController(MetricsService metrics,
                            DispatchQueue dispatchQueue,
                            LocationStore locationStore,
                            RealtimeHub realtimeHub,
                            SurgeService surgeService,
                            OrderRepository orderRepository,
                            DispatchOfferRepository offerRepository) {
        this.metrics = metrics;
        this.dispatchQueue = dispatchQueue;
        this.locationStore = locationStore;
        this.realtimeHub = realtimeHub;
        this.surgeService = surgeService;
        this.orderRepository = orderRepository;
        this.offerRepository = offerRepository;
    }

    @GetMapping("/")
    @Operation(hidden = true)
    public Map<String, Object> root() {
        return Map.of(
                "service", "tomato-live",
                "status", "ok",
                "docs", "/docs",
                "openapi", "/openapi.json"
        );
    }

    @GetMapping("/health")
    @Operation(summary = "Liveness probe")
    public Map<String, Object> health() {
        return Map.of("status", "ok", "timestamp", Instant.now());
    }

    @GetMapping("/ready")
    @Operation(summary = "Readiness probe")
    public Map<String, Object> ready() {
        long orders = orderRepository.count();
        return Map.of("status", "ready", "orders_count", orders);
    }

    @GetMapping("/api/metrics")
    @Operation(summary = "Live dispatch, location, payment, surge, and concurrency safety metrics")
    public Map<String, Object> metrics() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("orders_created", metrics.ordersCreated.get());
        m.put("idempotent_replays", metrics.idempotentReplays.get());
        m.put("orders_ready_unassigned", orderRepository.countByStatusAndRiderIdIsNull(OrderStatus.READY));
        m.put("pending_offers", offerRepository.countByStatus(OfferStatus.PENDING));
        m.put("dispatch_queue_depth", dispatchQueue.depth());
        m.put("online_riders", locationStore.countOnlineTotal(Instant.now()));
        m.put("location_pings", metrics.locationPings.get());
        m.put("offers_created", metrics.offersCreated.get());
        m.put("offers_accepted", metrics.offersAccepted.get());
        m.put("offers_expired", metrics.offersExpired.get());
        m.put("offers_rejected", metrics.offersRejected.get());
        m.put("batched_assignments", metrics.batchedAssignments.get());
        m.put("double_assign_prevented", metrics.doubleAssignPrevented.get());
        m.put("capacity_blocked", metrics.capacityBlocked.get());
        m.put("webhook_accepted", metrics.webhookAccepted.get());
        m.put("webhook_rejected", metrics.webhookRejected.get());
        m.put("webhook_duplicates", metrics.webhookDuplicates.get());
        m.put("rate_limited", metrics.rateLimited.get());
        m.put("active_sse_connections", realtimeHub.activeSseConnections());
        m.put("active_ws_connections", realtimeHub.activeWsConnections());
        m.put("surge_zones", surgeService.snapshot());
        return m;
    }
}
