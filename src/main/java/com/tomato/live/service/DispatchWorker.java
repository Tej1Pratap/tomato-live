package com.tomato.live.service;

import com.tomato.live.config.AppProperties;
import com.tomato.live.domain.*;
import com.tomato.live.repository.DispatchOfferRepository;
import com.tomato.live.repository.OrderEventRepository;
import com.tomato.live.repository.OrderRepository;
import com.tomato.live.repository.RiderRepository;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Async background dispatch worker pool driven by DispatchQueue.
 * Handles:
 *  - Nearest available online rider matching with expanding radius
 *  - Route-aware batching (2 orders on one corridor to one rider with spare capacity)
 *  - Surge-aware scoring and priority
 *  - Portable DB unique constraint preventing duplicate concurrent offers per order
 *  - 30-second offer timeout sweep and automatic escalation to next nearest rider
 *  - Durable recovery of READY unassigned orders
 */
@Service
public class DispatchWorker {
    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);

    private final DispatchQueue dispatchQueue;
    private final OrderRepository orderRepository;
    private final RiderRepository riderRepository;
    private final DispatchOfferRepository offerRepository;
    private final OrderEventRepository eventRepository;
    private final LocationStore locationStore;
    private final GeoService geoService;
    private final SurgeService surgeService;
    private final RealtimeHub realtimeHub;
    private final MetricsService metrics;
    private final AppProperties properties;
    private final TransactionTemplate txTemplate;

    private final AtomicBoolean running = new AtomicBoolean(true);
    private ExecutorService workerPool;

    public DispatchWorker(DispatchQueue dispatchQueue,
                          OrderRepository orderRepository,
                          RiderRepository riderRepository,
                          DispatchOfferRepository offerRepository,
                          OrderEventRepository eventRepository,
                          LocationStore locationStore,
                          GeoService geoService,
                          SurgeService surgeService,
                          RealtimeHub realtimeHub,
                          MetricsService metrics,
                          AppProperties properties,
                          PlatformTransactionManager transactionManager) {
        this.dispatchQueue = dispatchQueue;
        this.orderRepository = orderRepository;
        this.riderRepository = riderRepository;
        this.offerRepository = offerRepository;
        this.eventRepository = eventRepository;
        this.locationStore = locationStore;
        this.geoService = geoService;
        this.surgeService = surgeService;
        this.realtimeHub = realtimeHub;
        this.metrics = metrics;
        this.properties = properties;
        this.txTemplate = new TransactionTemplate(transactionManager);
    }

    @PostConstruct
    public void start() {
        int workerCount = Math.max(1, properties.dispatchWorkers());
        workerPool = Executors.newFixedThreadPool(workerCount, r -> {
            Thread t = new Thread(r);
            t.setName("dispatch-worker-" + t.threadId());
            t.setDaemon(true);
            return t;
        });
        for (int i = 0; i < workerCount; i++) {
            workerPool.submit(this::workerLoop);
        }
        // Durable startup recovery for any READY unassigned orders
        try {
            List<OrderEntity> waiting = orderRepository.findByStatusAndRiderIdIsNull(OrderStatus.READY);
            for (OrderEntity order : waiting) {
                if (offerRepository.findActiveOfferForOrder(order.getId(), OfferStatus.PENDING).isEmpty()) {
                    dispatchQueue.enqueue(order.getId(), 1, order.getSurgeMultiplier());
                }
            }
        } catch (Exception ex) {
            log.warn("Startup dispatch recovery skipped: {}", ex.getMessage());
        }
        log.info("Started {} async dispatch workers", workerCount);
    }

    @PreDestroy
    public void stop() {
        running.set(false);
        if (workerPool != null) {
            workerPool.shutdownNow();
        }
    }

    private void workerLoop() {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                DispatchQueue.DispatchJob job = dispatchQueue.poll(500, TimeUnit.MILLISECONDS);
                if (job == null) continue;
                txTemplate.executeWithoutResult(status -> processJobInternal(job));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (DataIntegrityViolationException dive) {
                // Concurrent worker raced and unique constraint uk_offers_one_active_per_order won — safe!
                log.debug("Concurrent dispatch offer suppressed by DB unique constraint");
            } catch (Exception ex) {
                log.error("Dispatch worker error: {}", ex.getMessage(), ex);
            }
        }
    }

    public void processJob(DispatchQueue.DispatchJob job) {
        txTemplate.executeWithoutResult(status -> processJobInternal(job));
    }

    private void processJobInternal(DispatchQueue.DispatchJob job) {
        OrderEntity order = orderRepository.findByIdForUpdate(job.orderId()).orElse(null);
        if (order == null || order.getStatus() != OrderStatus.READY || order.getRiderId() != null) {
            return;
        }

        Instant now = Instant.now();
        Optional<DispatchOfferEntity> existing = offerRepository.findActiveOfferForOrder(order.getId(), OfferStatus.PENDING);
        if (existing.isPresent()) {
            if (existing.get().getExpiresAt().isAfter(now)) {
                return; // already has live active offer
            }
            // Expired inline — clear it
            DispatchOfferEntity exp = existing.get();
            exp.setStatus(OfferStatus.EXPIRED);
            exp.setActiveOrderKey(null);
            exp.setRespondedAt(now);
            offerRepository.save(exp);
            metrics.offersExpired.incrementAndGet();
        }

        double surge = surgeService.computeSurgeMultiplier(order.getPickupLat(), order.getPickupLng());
        order.setSurgeMultiplier(surge);

        // Expand radius progressively on retry waves
        double radiusKm = Math.min(
                properties.dispatchMaxRadiusKm(),
                properties.dispatchInitialRadiusKm() * Math.pow(1.5, Math.max(0, job.attempt() - 1))
        );

        List<LocationStore.NearbyRider> nearby = locationStore.findNearbyOnline(
                order.getPickupLat(), order.getPickupLng(), radiusKm, now);

        Set<String> triedRiders = new HashSet<>(offerRepository.findTriedRiderIds(order.getId()));
        Map<String, Long> pendingByRider = new HashMap<>();
        for (String rid : offerRepository.findRiderIdsWithPendingOffer(OfferStatus.PENDING, now)) {
            pendingByRider.merge(rid, 1L, Long::sum);
        }

        List<String> candidateIds = nearby.stream().map(n -> n.location().riderId()).toList();
        if (candidateIds.isEmpty()) {
            order.setDispatchStatus(DispatchStatus.NO_RIDER);
            order.setUpdatedAt(now);
            orderRepository.save(order);
            return;
        }

        Map<String, RiderEntity> ridersMap = new HashMap<>();
        for (RiderEntity r : riderRepository.findByIdIn(candidateIds)) {
            ridersMap.put(r.getId(), r);
        }

        // Choose best scoring rider (nearest distance, batch bonus, load penalty)
        Candidate best = pickBestCandidate(order, nearby, ridersMap, triedRiders, pendingByRider, false);
        if (best == null) {
            // Fallback: allow riders who already have a pending offer as long as active_order_count < capacity
            best = pickBestCandidate(order, nearby, ridersMap, triedRiders, pendingByRider, true);
        }

        if (best == null) {
            order.setDispatchStatus(DispatchStatus.NO_RIDER);
            order.setUpdatedAt(now);
            orderRepository.save(order);
            return;
        }

        String offerId = "off_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        Instant expiresAt = now.plusSeconds(properties.offerTimeoutSeconds());

        DispatchOfferEntity offer = new DispatchOfferEntity();
        offer.setOfferId(offerId);
        offer.setOrderId(order.getId());
        offer.setActiveOrderKey(order.getId()); // Enforces unique single active offer per order!
        offer.setRiderId(best.riderId());
        offer.setStatus(OfferStatus.PENDING);
        offer.setAttemptNumber(job.attempt());
        offer.setDistanceKm(round2(best.distanceKm()));
        offer.setSurgeMultiplier(surge);
        offer.setBatched(best.batched());
        offer.setCreatedAt(now);
        offer.setExpiresAt(expiresAt);
        offerRepository.save(offer);

        order.setDispatchStatus(DispatchStatus.OFFERED);
        order.setUpdatedAt(now);
        orderRepository.save(order);

        eventRepository.save(new OrderEventEntity(
                order.getId(), "OFFER_CREATED", best.riderId(), "system",
                "Offer " + offerId + " sent to rider " + best.riderId() + " (" + round2(best.distanceKm()) + " km, attempt #" + job.attempt()
                        + (best.batched() ? ", route-batched" : "") + ")",
                now
        ));

        metrics.offersCreated.incrementAndGet();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("order_id", order.getId());
        payload.put("offer_id", offerId);
        payload.put("rider_id", best.riderId());
        payload.put("distance_km", round2(best.distanceKm()));
        payload.put("surge_multiplier", surge);
        payload.put("batched", best.batched());
        payload.put("expires_at", expiresAt.toString());
        payload.put("attempt", job.attempt());
        realtimeHub.publishAfterCommit(order.getId(), "offer_created", payload);
    }

    private Candidate pickBestCandidate(OrderEntity order,
                                        List<LocationStore.NearbyRider> nearby,
                                        Map<String, RiderEntity> ridersMap,
                                        Set<String> triedRiders,
                                        Map<String, Long> pendingByRider,
                                        boolean allowWithPending) {
        Candidate best = null;
        for (LocationStore.NearbyRider nr : nearby) {
            String rid = nr.location().riderId();
            if (triedRiders.contains(rid)) continue;
            RiderEntity rider = ridersMap.get(rid);
            if (rider == null) continue;
            if (rider.getActiveOrderCount() >= rider.getCapacity()) continue;

            long pending = pendingByRider.getOrDefault(rid, 0L);
            if (!allowWithPending && rider.getActiveOrderCount() + pending >= rider.getCapacity()) {
                continue;
            }

            boolean batched = false;
            double batchBonusKm = 0.0;
            if (rider.getActiveOrderCount() > 0) {
                List<OrderEntity> activeOrders = orderRepository.findByRiderIdAndStatusIn(
                        rid, List.of(OrderStatus.READY, OrderStatus.PICKED_UP));
                for (OrderEntity existing : activeOrders) {
                    double pickupDist = geoService.haversineKm(
                            existing.getPickupLat(), existing.getPickupLng(),
                            order.getPickupLat(), order.getPickupLng());
                    double dropoffDist = geoService.haversineKm(
                            existing.getDropoffLat(), existing.getDropoffLng(),
                            order.getDropoffLat(), order.getDropoffLng());
                    if (pickupDist <= properties.batchPickupRadiusKm()
                            && dropoffDist <= properties.batchDropoffRadiusKm()) {
                        batched = true;
                        batchBonusKm = 0.8; // strongly prefer batching orders on the same route!
                        break;
                    }
                }
            }

            double loadPenaltyKm = rider.getActiveOrderCount() * 0.35 + pending * 0.5;
            double score = nr.distanceKm() + loadPenaltyKm - batchBonusKm;

            if (best == null || score < best.score()) {
                best = new Candidate(rid, nr.distanceKm(), score, batched);
            }
        }
        return best;
    }

    /**
     * Sweeps expired PENDING offers every second and escalates their orders to the next nearest rider.
     * Also retries NO_RIDER orders when riders come online or free up capacity.
     */
    @Scheduled(fixedDelayString = "${tomato.offer-sweep-interval-ms:1000}")
    public void sweepExpiredOffersAndRetry() {
        Instant now = Instant.now();
        List<DispatchOfferEntity> expired = offerRepository.findByStatusAndExpiresAtLessThanEqual(OfferStatus.PENDING, now);
        for (DispatchOfferEntity offerRef : expired) {
            txTemplate.executeWithoutResult(status -> {
                OrderEntity order = orderRepository.findByIdForUpdate(offerRef.getOrderId()).orElse(null);
                DispatchOfferEntity lockedOffer = offerRepository.findByIdForUpdate(offerRef.getOfferId()).orElse(null);
                if (lockedOffer == null || lockedOffer.getStatus() != OfferStatus.PENDING) return;

                lockedOffer.setStatus(OfferStatus.EXPIRED);
                lockedOffer.setActiveOrderKey(null);
                lockedOffer.setRespondedAt(now);
                offerRepository.save(lockedOffer);
                metrics.offersExpired.incrementAndGet();

                if (order != null && order.getStatus() == OrderStatus.READY && order.getRiderId() == null) {
                    order.setDispatchStatus(DispatchStatus.WAITING);
                    order.setUpdatedAt(now);
                    orderRepository.save(order);
                    eventRepository.save(new OrderEventEntity(
                            order.getId(), "OFFER_EXPIRED", lockedOffer.getRiderId(), "system",
                            "Offer " + lockedOffer.getOfferId() + " expired after timeout; escalating to next rider",
                            now
                    ));
                    final String oid = order.getId();
                    final int nextAttempt = lockedOffer.getAttemptNumber() + 1;
                    final double surge = order.getSurgeMultiplier();
                    org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                            new org.springframework.transaction.support.TransactionSynchronization() {
                                @Override
                                public void afterCommit() {
                                    dispatchQueue.enqueue(oid, nextAttempt, surge);
                                }
                            });
                }
            });
        }

        // Re-try READY unassigned orders in NO_RIDER state (e.g. a rider just came online or freed capacity)
        List<OrderEntity> waiting = orderRepository.findByStatusAndRiderIdIsNull(OrderStatus.READY);
        for (OrderEntity order : waiting) {
            if (order.getDispatchStatus() == DispatchStatus.NO_RIDER) {
                int attempts = offerRepository.findByOrderIdOrderByCreatedAtAsc(order.getId()).size();
                if (attempts < 20) {
                    dispatchQueue.enqueue(order.getId(), attempts + 1, order.getSurgeMultiplier());
                }
            }
        }
    }

    private double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private record Candidate(String riderId, double distanceKm, double score, boolean batched) {}
}
