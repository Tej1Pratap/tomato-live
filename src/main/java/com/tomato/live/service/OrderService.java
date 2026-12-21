package com.tomato.live.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.domain.*;
import com.tomato.live.error.ApiException;
import com.tomato.live.repository.*;
import com.tomato.live.security.ActorPrincipal;
import com.tomato.live.security.Role;
import com.tomato.live.web.dto.Dtos;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

@Service
public class OrderService {
    private final OrderRepository orderRepository;
    private final OrderEventRepository eventRepository;
    private final ActorRepository actorRepository;
    private final RiderRepository riderRepository;
    private final DispatchOfferRepository offerRepository;
    private final OrderStateMachine stateMachine;
    private final DispatchQueue dispatchQueue;
    private final LocationStore locationStore;
    private final GeoService geoService;
    private final SurgeService surgeService;
    private final RealtimeHub realtimeHub;
    private final MetricsService metrics;
    private final ObjectMapper objectMapper;

    public OrderService(OrderRepository orderRepository,
                        OrderEventRepository eventRepository,
                        ActorRepository actorRepository,
                        RiderRepository riderRepository,
                        DispatchOfferRepository offerRepository,
                        OrderStateMachine stateMachine,
                        DispatchQueue dispatchQueue,
                        LocationStore locationStore,
                        GeoService geoService,
                        SurgeService surgeService,
                        RealtimeHub realtimeHub,
                        MetricsService metrics,
                        ObjectMapper objectMapper) {
        this.orderRepository = orderRepository;
        this.eventRepository = eventRepository;
        this.actorRepository = actorRepository;
        this.riderRepository = riderRepository;
        this.offerRepository = offerRepository;
        this.stateMachine = stateMachine;
        this.dispatchQueue = dispatchQueue;
        this.locationStore = locationStore;
        this.geoService = geoService;
        this.surgeService = surgeService;
        this.realtimeHub = realtimeHub;
        this.metrics = metrics;
        this.objectMapper = objectMapper;
    }

    public record CreateOrderResult(Dtos.OrderResponse order, boolean replayed) {}

    @Transactional
    public CreateOrderResult createOrder(Dtos.CreateOrderRequest req, String idempotencyKey, ActorPrincipal actor) {
        if (actor.role() != Role.CUSTOMER && !actor.isAdmin()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only customers or admins can place orders");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_IDEMPOTENCY_KEY", "Idempotency-Key header is required");
        }
        String key = idempotencyKey.trim();
        if (key.length() > 128) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be <= 128 chars");
        }

        String customerId = actor.isAdmin() && req.customerId() != null && !req.customerId().isBlank()
                ? req.customerId().trim()
                : actor.id();

        if (!actor.isAdmin() && req.customerId() != null && !req.customerId().isBlank()
                && !req.customerId().equals(actor.id())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "customer_id must match authenticated customer");
        }

        String requestHash = hashRequest(customerId, req);

        // Fast idempotency lookup
        Optional<OrderEntity> existingOpt = orderRepository.findByCustomerIdAndIdempotencyKey(customerId, key);
        if (existingOpt.isPresent()) {
            OrderEntity existing = existingOpt.get();
            if (!existing.getRequestHash().equals(requestHash)) {
                throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
                        "Idempotency-Key already used with a different order payload");
            }
            metrics.idempotentReplays.incrementAndGet();
            return new CreateOrderResult(toResponse(existing), true);
        }

        ActorEntity restaurant = actorRepository.findById(req.restaurantId())
                .filter(a -> a.getRole() == Role.RESTAURANT)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RESTAURANT_NOT_FOUND",
                        "Restaurant not found: " + req.restaurantId()));

        ActorEntity customer = actorRepository.findById(customerId).orElse(null);

        double pickupLat = restaurant.getDefaultLat() != null ? restaurant.getDefaultLat() : 12.9716;
        double pickupLng = restaurant.getDefaultLng() != null ? restaurant.getDefaultLng() : 77.5946;

        double dropoffLat;
        double dropoffLng;
        if (req.dropoff() != null) {
            dropoffLat = req.dropoff().lat();
            dropoffLng = req.dropoff().lng();
        } else if (customer != null && customer.getDefaultLat() != null && customer.getDefaultLng() != null) {
            dropoffLat = customer.getDefaultLat();
            dropoffLng = customer.getDefaultLng();
        } else {
            dropoffLat = pickupLat + 0.012;
            dropoffLng = pickupLng + 0.010;
        }

        BigDecimal total = BigDecimal.ZERO;
        for (Dtos.OrderItemInput item : req.items()) {
            total = total.add(item.unitPrice().multiply(BigDecimal.valueOf(item.quantity())));
        }
        total = total.setScale(2, RoundingMode.HALF_UP);

        String itemsJson;
        try {
            itemsJson = objectMapper.writeValueAsString(req.items());
        } catch (Exception e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ITEMS", "Unable to serialize order items");
        }

        Instant now = Instant.now();
        String orderId = "ord_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        double surge = surgeService.computeSurgeMultiplier(pickupLat, pickupLng);

        OrderEntity order = new OrderEntity();
        order.setId(orderId);
        order.setCustomerId(customerId);
        order.setRestaurantId(restaurant.getId());
        order.setIdempotencyKey(key);
        order.setRequestHash(requestHash);
        order.setStatus(OrderStatus.PLACED);
        order.setPaymentStatus(PaymentStatus.PENDING);
        order.setDispatchStatus(DispatchStatus.WAITING);
        order.setItemsJson(itemsJson);
        order.setTotal(total);
        order.setPickupLat(pickupLat);
        order.setPickupLng(pickupLng);
        order.setDropoffLat(dropoffLat);
        order.setDropoffLng(dropoffLng);
        order.setSurgeMultiplier(surge);
        order.setCreatedAt(now);
        order.setUpdatedAt(now);

        try {
            orderRepository.saveAndFlush(order);
        } catch (DataIntegrityViolationException dive) {
            // Concurrent duplicate request with same (customer_id, idempotency_key)
            OrderEntity concurrent = orderRepository.findByCustomerIdAndIdempotencyKey(customerId, key)
                    .orElseThrow(() -> dive);
            if (!concurrent.getRequestHash().equals(requestHash)) {
                throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
                        "Idempotency-Key already used with a different order payload");
            }
            metrics.idempotentReplays.incrementAndGet();
            return new CreateOrderResult(toResponse(concurrent), true);
        }

        eventRepository.save(new OrderEventEntity(
                orderId, "ORDER_PLACED", actor.id(), actor.role().lower(),
                "Order placed with total " + total, now
        ));
        metrics.ordersCreated.incrementAndGet();

        Dtos.OrderResponse response = toResponse(order);
        realtimeHub.publishAfterCommit(orderId, "status", statusEventPayload(order, response));
        return new CreateOrderResult(response, false);
    }

    @Transactional
    public Dtos.OrderResponse updateStatus(String orderId, Dtos.OrderStatusUpdateRequest req, ActorPrincipal actor) {
        OrderStatus target;
        try {
            target = OrderStatus.valueOf(req.status().trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_STATUS",
                    "Unknown order status: " + req.status());
        }

        OrderEntity order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        stateMachine.validateTransition(order, target, actor);

        Instant now = Instant.now();
        OrderStatus previous = order.getStatus();
        order.setStatus(target);
        order.setUpdatedAt(now);

        boolean shouldEnqueueDispatch = false;

        switch (target) {
            case ACCEPTED -> order.setAcceptedAt(now);
            case READY -> {
                order.setReadyAt(now);
                order.setDispatchStatus(DispatchStatus.WAITING);
                shouldEnqueueDispatch = true;
            }
            case PICKED_UP -> order.setPickedUpAt(now);
            case DELIVERED -> {
                order.setDeliveredAt(now);
                if (order.getRiderId() != null) {
                    riderRepository.decrementActiveOrders(order.getRiderId(), now);
                }
            }
            case CANCELLED -> {
                order.setCancelledAt(now);
                order.setCancellationReason(req.reason());
                // Cancel any pending offers on this order
                List<DispatchOfferEntity> offers = offerRepository.findByOrderIdOrderByCreatedAtAsc(order.getId());
                for (DispatchOfferEntity offer : offers) {
                    if (offer.getStatus() == OfferStatus.PENDING) {
                        offer.setStatus(OfferStatus.CANCELLED);
                        offer.setActiveOrderKey(null);
                        offer.setRespondedAt(now);
                        offerRepository.save(offer);
                    }
                }
                if (order.getRiderId() != null) {
                    riderRepository.decrementActiveOrders(order.getRiderId(), now);
                }
            }
            default -> {
            }
        }

        orderRepository.save(order);
        String msg = "Order transitioned " + previous + " -> " + target
                + (req.reason() != null && !req.reason().isBlank() ? " (" + req.reason().trim() + ")" : "");
        eventRepository.save(new OrderEventEntity(orderId, "STATUS_" + target.name(), actor.id(), actor.role().lower(), msg, now));

        if (shouldEnqueueDispatch) {
            // Async dispatch strictly AFTER DB commit so workers see READY state immediately!
            final double surge = order.getSurgeMultiplier();
            if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
                org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                        new org.springframework.transaction.support.TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                dispatchQueue.enqueue(orderId, 1, surge);
                            }
                        }
                );
            } else {
                dispatchQueue.enqueue(orderId, 1, surge);
            }
        }

        Dtos.OrderResponse response = toResponse(order);
        realtimeHub.publishAfterCommit(orderId, "status", statusEventPayload(order, response));
        return response;
    }

    @Transactional(readOnly = true)
    public Dtos.OrderResponse getOrder(String orderId, ActorPrincipal actor) {
        OrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));
        ensureCanView(order, actor);
        return toResponse(order);
    }

    @Transactional(readOnly = true)
    public List<Dtos.OrderResponse> listOrders(ActorPrincipal actor) {
        List<OrderEntity> orders = switch (actor.role()) {
            case ADMIN -> orderRepository.findAll();
            case CUSTOMER -> orderRepository.findByCustomerIdOrderByCreatedAtDesc(actor.id());
            case RESTAURANT -> orderRepository.findByRestaurantIdOrderByCreatedAtDesc(actor.id());
            case RIDER -> orderRepository.findByRiderIdOrderByCreatedAtDesc(actor.id());
        };
        return orders.stream().map(this::toResponse).toList();
    }

    public void ensureCanView(OrderEntity order, ActorPrincipal actor) {
        if (actor.isAdmin()) return;
        if (actor.role() == Role.CUSTOMER && order.getCustomerId().equals(actor.id())) return;
        if (actor.role() == Role.RESTAURANT && order.getRestaurantId().equals(actor.id())) return;
        if (actor.role() == Role.RIDER) {
            if (actor.id().equals(order.getRiderId())) return;
            boolean hasOffer = offerRepository.findByOrderIdOrderByCreatedAtAsc(order.getId()).stream()
                    .anyMatch(o -> o.getRiderId().equals(actor.id()));
            if (hasOffer) return;
        }
        throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not allowed to view this order");
    }

    public Dtos.OrderResponse toResponse(OrderEntity order) {
        List<Dtos.OrderItemInput> items;
        try {
            items = objectMapper.readValue(order.getItemsJson(), new TypeReference<>() {});
        } catch (Exception e) {
            items = List.of();
        }

        LocationStore.RiderLocation riderLoc = null;
        Dtos.RiderSnapshot riderSnap = null;
        if (order.getRiderId() != null) {
            riderLoc = locationStore.getLatest(order.getRiderId()).orElse(null);
            boolean online = locationStore.isOnline(order.getRiderId(), Instant.now());
            if (riderLoc != null) {
                riderSnap = new Dtos.RiderSnapshot(
                        order.getRiderId(), online, riderLoc.lat(), riderLoc.lng(),
                        riderLoc.heading(), riderLoc.speedKmh(), riderLoc.lastSeenAt()
                );
            } else {
                RiderEntity riderEntity = riderRepository.findById(order.getRiderId()).orElse(null);
                if (riderEntity != null) {
                    riderSnap = new Dtos.RiderSnapshot(
                            riderEntity.getId(), riderEntity.isOnline(), riderEntity.getLastLat(), riderEntity.getLastLng(),
                            riderEntity.getHeading(), riderEntity.getSpeedKmh(), riderEntity.getLastSeenAt()
                    );
                }
            }
        }

        GeoService.EtaEstimate eta = geoService.estimateOrderEta(order, riderLoc);
        List<Dtos.OrderEventView> events = eventRepository.findByOrderIdOrderByCreatedAtAscIdAsc(order.getId()).stream()
                .map(ev -> new Dtos.OrderEventView(ev.getEventType(), ev.getActorId(), ev.getActorRole(), ev.getMessage(), ev.getCreatedAt()))
                .toList();

        return new Dtos.OrderResponse(
                order.getId(),
                order.getStatus().name(),
                order.getTotal(),
                order.getPaymentStatus().name(),
                order.getDispatchStatus().name(),
                order.getCustomerId(),
                order.getRestaurantId(),
                order.getRiderId(),
                items,
                new Dtos.LatLng(order.getPickupLat(), order.getPickupLng()),
                new Dtos.LatLng(order.getDropoffLat(), order.getDropoffLng()),
                eta.etaSeconds(),
                eta.etaMinutes(),
                eta.distanceRemainingKm(),
                eta.leg(),
                order.getSurgeMultiplier(),
                order.getBatchId(),
                order.getCancellationReason(),
                riderSnap,
                order.getCreatedAt(),
                order.getAcceptedAt(),
                order.getReadyAt(),
                order.getAssignedAt(),
                order.getPickedUpAt(),
                order.getDeliveredAt(),
                order.getCancelledAt(),
                order.getUpdatedAt(),
                events
        );
    }

    private Map<String, Object> statusEventPayload(OrderEntity order, Dtos.OrderResponse resp) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("order_id", order.getId());
        m.put("status", order.getStatus().name());
        m.put("payment_status", order.getPaymentStatus().name());
        m.put("dispatch_status", order.getDispatchStatus().name());
        m.put("rider_id", order.getRiderId());
        m.put("eta_seconds", resp.etaSeconds());
        m.put("eta_minutes", resp.etaMinutes());
        m.put("distance_remaining_km", resp.distanceRemainingKm());
        m.put("leg", resp.leg());
        m.put("updated_at", order.getUpdatedAt());
        return m;
    }

    private String hashRequest(String customerId, Dtos.CreateOrderRequest req) {
        try {
            String canonical = customerId + "|" + req.restaurantId() + "|"
                    + objectMapper.writeValueAsString(req.items()) + "|"
                    + (req.dropoff() == null ? "default" : req.dropoff().lat() + "," + req.dropoff().lng());
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to hash order request", e);
        }
    }
}
