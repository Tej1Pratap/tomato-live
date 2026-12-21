package com.tomato.live.service;

import com.tomato.live.domain.*;
import com.tomato.live.error.ApiException;
import com.tomato.live.repository.DispatchOfferRepository;
import com.tomato.live.repository.OrderEventRepository;
import com.tomato.live.repository.OrderRepository;
import com.tomato.live.repository.RiderRepository;
import com.tomato.live.security.ActorPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

@Service
public class OfferService {
    private final DispatchOfferRepository offerRepository;
    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final OrderEventRepository eventRepository;
    private final LocationStore locationStore;
    private final GeoService geoService;
    private final RealtimeHub realtimeHub;
    private final DispatchQueue dispatchQueue;
    private final MetricsService metrics;

    public OfferService(DispatchOfferRepository offerRepository,
                        OrderRepository orderRepository,
                        RiderRepository riderRepository,
                        OrderEventRepository eventRepository,
                        LocationStore locationStore,
                        GeoService geoService,
                        RealtimeHub realtimeHub,
                        DispatchQueue dispatchQueue,
                        MetricsService metrics) {
        this.offerRepository = offerRepository;
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.eventRepository = eventRepository;
        this.locationStore = locationStore;
        this.geoService = geoService;
        this.realtimeHub = realtimeHub;
        this.dispatchQueue = dispatchQueue;
        this.metrics = metrics;
    }

    /**
     * Atomically accepts a dispatch offer with ZERO risk of double assignment or exceeding rider capacity.
     *
     * Lock & update invariants:
     * 1. Look up offer to get orderId.
     * 2. Acquire PESSIMISTIC_WRITE lock on the Order row (single canonical lock root -> deadlock-free).
     * 3. Validate offer belongs to rider, is PENDING, and has NOT expired (reject late accepts with 409 OFFER_EXPIRED).
     * 4. Atomic conditional UPDATE on Rider: active_order_count = active_order_count + 1 WHERE active_order_count < capacity.
     * 5. Atomic conditional UPDATE on Order: rider_id = :riderId WHERE status = 'READY' AND rider_id IS NULL.
     * 6. If either conditional UPDATE affects 0 rows, transaction rolls back cleanly!
     * 7. Clear active_order_key, mark offer ACCEPTED, cancel any sibling offers, link batch_id if route overlaps.
     */
    @Transactional
    public Map<String, Object> acceptOffer(String riderId, String offerId, ActorPrincipal actor) {
        if (!actor.isAdmin() && !actor.id().equals(riderId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot accept offers for another rider");
        }

        // Fast lookup to get orderId for canonical lock ordering (Order -> Offer -> Rider)
        DispatchOfferEntity offerRef = offerRepository.findById(offerId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Offer not found"));

        if (!offerRef.getRiderId().equals(riderId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Offer does not belong to rider " + riderId);
        }

        // Canonical lock root: Order row
        OrderEntity order = orderRepository.findByIdForUpdate(offerRef.getOrderId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        DispatchOfferEntity offer = offerRepository.findByIdForUpdate(offerId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Offer not found"));

        Instant now = Instant.now();

        if (offer.getStatus() == OfferStatus.EXPIRED
                || (offer.getStatus() == OfferStatus.PENDING && !offer.getExpiresAt().isAfter(now))) {
            if (offer.getStatus() == OfferStatus.PENDING) {
                offer.setStatus(OfferStatus.EXPIRED);
                offer.setActiveOrderKey(null);
                offer.setRespondedAt(now);
                offerRepository.save(offer);
                metrics.offersExpired.incrementAndGet();
                if (order.getStatus() == OrderStatus.READY && order.getRiderId() == null) {
                    order.setDispatchStatus(DispatchStatus.WAITING);
                    order.setUpdatedAt(now);
                    orderRepository.save(order);
                    enqueueAfterCommit(order.getId(), offer.getAttemptNumber() + 1, order.getSurgeMultiplier());
                }
            }
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_EXPIRED", "Offer has expired and is no longer valid");
        }

        if (offer.getStatus() == OfferStatus.ACCEPTED) {
            metrics.doubleAssignPrevented.incrementAndGet();
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_ALREADY_ACCEPTED", "Offer was already accepted");
        }

        if (offer.getStatus() != OfferStatus.PENDING) {
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_NOT_ACTIVE", "Offer is " + offer.getStatus());
        }

        if (order.getStatus() != OrderStatus.READY || order.getRiderId() != null) {
            offer.setStatus(OfferStatus.CANCELLED);
            offer.setActiveOrderKey(null);
            offer.setRespondedAt(now);
            offerRepository.save(offer);
            metrics.doubleAssignPrevented.incrementAndGet();
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_ALREADY_ASSIGNED",
                    "Order is no longer available for assignment (status=" + order.getStatus() + ")");
        }

        // Atomic capacity guard
        int riderUpdated = riderRepository.tryIncrementActiveOrders(riderId, now);
        if (riderUpdated == 0) {
            metrics.capacityBlocked.incrementAndGet();
            throw new ApiException(HttpStatus.CONFLICT, "RIDER_AT_CAPACITY", "Rider has reached maximum carrying capacity");
        }

        // Atomic single-assignment guard (rolling back this txn automatically rolls back rider increment above!)
        int orderUpdated = orderRepository.tryAssignRider(order.getId(), riderId, OrderStatus.READY, DispatchStatus.ASSIGNED, now);
        if (orderUpdated == 0) {
            metrics.doubleAssignPrevented.incrementAndGet();
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_ALREADY_ASSIGNED", "Order already assigned to another rider");
        }

        // Update offer -> ACCEPTED
        offer.setStatus(OfferStatus.ACCEPTED);
        offer.setActiveOrderKey(null);
        offer.setRespondedAt(now);
        offerRepository.save(offer);

        // Cancel any other stray pending offers on the same order
        List<DispatchOfferEntity> allOffers = offerRepository.findByOrderIdOrderByCreatedAtAsc(order.getId());
        for (DispatchOfferEntity other : allOffers) {
            if (!other.getOfferId().equals(offerId) && other.getStatus() == OfferStatus.PENDING) {
                other.setStatus(OfferStatus.CANCELLED);
                other.setActiveOrderKey(null);
                other.setRespondedAt(now);
                offerRepository.save(other);
            }
        }

        // Bonus: Batch linking if rider already carries an active order
        OrderEntity refreshedOrder = orderRepository.findById(order.getId()).orElse(order);
        String batchId = null;
        if (offer.isBatched()) {
            List<OrderEntity> activeOrders = orderRepository.findByRiderIdAndStatusIn(
                    riderId, List.of(OrderStatus.READY, OrderStatus.PICKED_UP));
            for (OrderEntity existing : activeOrders) {
                if (!existing.getId().equals(refreshedOrder.getId())) {
                    batchId = existing.getBatchId() != null ? existing.getBatchId()
                            : "batch_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                    existing.setBatchId(batchId);
                    existing.setUpdatedAt(now);
                    orderRepository.save(existing);
                    refreshedOrder.setBatchId(batchId);
                    orderRepository.save(refreshedOrder);
                    metrics.batchedAssignments.incrementAndGet();
                    break;
                }
            }
        }

        eventRepository.save(new OrderEventEntity(
                order.getId(), "RIDER_ASSIGNED", riderId, "rider",
                "Rider " + riderId + " accepted offer " + offerId + (batchId != null ? " (batched: " + batchId + ")" : ""),
                now
        ));

        metrics.offersAccepted.incrementAndGet();

        // Publish realtime event strictly AFTER transaction commits
        LocationStore.RiderLocation loc = locationStore.getLatest(riderId).orElse(null);
        GeoService.EtaEstimate eta = geoService.estimateOrderEta(refreshedOrder, loc);

        Map<String, Object> eventPayload = new LinkedHashMap<>();
        eventPayload.put("order_id", refreshedOrder.getId());
        eventPayload.put("status", refreshedOrder.getStatus().name());
        eventPayload.put("dispatch_status", DispatchStatus.ASSIGNED.name());
        eventPayload.put("rider_id", riderId);
        eventPayload.put("offer_id", offerId);
        eventPayload.put("eta_seconds", eta.etaSeconds());
        eventPayload.put("eta_minutes", eta.etaMinutes());
        eventPayload.put("distance_remaining_km", eta.distanceRemainingKm());
        eventPayload.put("leg", eta.leg());
        if (batchId != null) {
            eventPayload.put("batch_id", batchId);
        }
        if (loc != null) {
            eventPayload.put("rider", Map.of(
                    "id", riderId,
                    "lat", loc.lat(),
                    "lng", loc.lng(),
                    "heading", loc.heading() == null ? 0.0 : loc.heading(),
                    "speed_kmh", loc.speedKmh() == null ? 24.0 : loc.speedKmh()
            ));
        }
        realtimeHub.publishAfterCommit(refreshedOrder.getId(), "rider_assigned", eventPayload);

        RiderEntity rider = riderRepository.findById(riderId).orElse(null);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("offer_id", offerId);
        response.put("order_id", refreshedOrder.getId());
        response.put("rider_id", riderId);
        response.put("status", "ACCEPTED");
        response.put("order_status", refreshedOrder.getStatus().name());
        response.put("dispatch_status", DispatchStatus.ASSIGNED.name());
        response.put("batched", batchId != null);
        if (batchId != null) {
            response.put("batch_id", batchId);
        }
        if (rider != null) {
            response.put("active_order_count", rider.getActiveOrderCount());
            response.put("capacity", rider.getCapacity());
        }
        response.put("eta_seconds", eta.etaSeconds());
        response.put("eta_minutes", eta.etaMinutes());
        return response;
    }

    @Transactional
    public Map<String, Object> rejectOffer(String riderId, String offerId, ActorPrincipal actor) {
        if (!actor.isAdmin() && !actor.id().equals(riderId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Cannot reject offers for another rider");
        }
        DispatchOfferEntity offerRef = offerRepository.findById(offerId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Offer not found"));
        if (!offerRef.getRiderId().equals(riderId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Offer does not belong to rider " + riderId);
        }

        OrderEntity order = orderRepository.findByIdForUpdate(offerRef.getOrderId())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));
        DispatchOfferEntity offer = offerRepository.findByIdForUpdate(offerId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Offer not found"));

        if (offer.getStatus() != OfferStatus.PENDING) {
            throw new ApiException(HttpStatus.CONFLICT, "OFFER_NOT_ACTIVE", "Offer is already " + offer.getStatus());
        }

        Instant now = Instant.now();
        offer.setStatus(OfferStatus.REJECTED);
        offer.setActiveOrderKey(null);
        offer.setRespondedAt(now);
        offerRepository.save(offer);
        metrics.offersRejected.incrementAndGet();

        if (order.getStatus() == OrderStatus.READY && order.getRiderId() == null) {
            order.setDispatchStatus(DispatchStatus.WAITING);
            order.setUpdatedAt(now);
            orderRepository.save(order);
            enqueueAfterCommit(order.getId(), offer.getAttemptNumber() + 1, order.getSurgeMultiplier());
        }

        return Map.of("offer_id", offerId, "order_id", order.getId(), "status", "REJECTED");
    }

    private void enqueueAfterCommit(String orderId, int attempt, double surgeMultiplier) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            dispatchQueue.enqueue(orderId, attempt, surgeMultiplier);
                        }
                    });
        } else {
            dispatchQueue.enqueue(orderId, attempt, surgeMultiplier);
        }
    }
}
