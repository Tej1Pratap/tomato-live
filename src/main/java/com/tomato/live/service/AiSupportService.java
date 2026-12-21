package com.tomato.live.service;

import com.tomato.live.domain.*;
import com.tomato.live.error.ApiException;
import com.tomato.live.repository.DispatchOfferRepository;
import com.tomato.live.repository.OrderRepository;
import com.tomato.live.security.ActorPrincipal;
import com.tomato.live.security.Role;
import com.tomato.live.web.dto.Dtos;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tool-grounded AI Support service.
 * Answers "where is my order?" and "why is it late?" ONLY through real tool calls
 * against live DB & location store state — never invents an order status or ETA.
 */
@Service
public class AiSupportService {
    private static final Pattern ORDER_ID_PATTERN = Pattern.compile("\\b(ord_[a-zA-Z0-9]+)\\b");

    private final OrderRepository orderRepository;
    private final DispatchOfferRepository offerRepository;
    private final LocationStore locationStore;
    private final GeoService geoService;

    public AiSupportService(OrderRepository orderRepository,
                            DispatchOfferRepository offerRepository,
                            LocationStore locationStore,
                            GeoService geoService) {
        this.orderRepository = orderRepository;
        this.offerRepository = offerRepository;
        this.locationStore = locationStore;
        this.geoService = geoService;
    }

    @Transactional(readOnly = true)
    public Dtos.SupportAskResponse ask(Dtos.SupportAskRequest req, ActorPrincipal actor) {
        String orderId = req.orderId();
        if (orderId == null || orderId.isBlank()) {
            Matcher m = ORDER_ID_PATTERN.matcher(req.question());
            if (m.find()) {
                orderId = m.group(1);
            }
        }
        List<Dtos.SupportToolCall> toolCalls = new ArrayList<>();

        if (orderId == null || orderId.isBlank()) {
            return new Dtos.SupportAskResponse(
                    null,
                    "Please provide an order_id (for example, ord_...) so I can look up your live order status from our system.",
                    null,
                    null,
                    true,
                    "tool_grounded",
                    toolCalls
            );
        }

        // Tool 1: get_order_status
        Optional<OrderEntity> orderOpt = orderRepository.findById(orderId);
        if (orderOpt.isEmpty()) {
            toolCalls.add(new Dtos.SupportToolCall(
                    "get_order_status",
                    Map.of("order_id", orderId),
                    Map.of("found", false)
            ));
            return new Dtos.SupportAskResponse(
                    orderId,
                    "I checked our order database and could not find an order with ID " + orderId + ". Please double-check the ID.",
                    null,
                    null,
                    true,
                    "tool_grounded",
                    toolCalls
            );
        }

        OrderEntity order = orderOpt.get();
        if (!actor.isAdmin() && actor.role() == Role.CUSTOMER && !order.getCustomerId().equals(actor.id())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Customers can only ask about their own orders");
        }
        if (!actor.isAdmin() && actor.role() == Role.RESTAURANT && !order.getRestaurantId().equals(actor.id())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Restaurants can only ask about their own orders");
        }

        Map<String, Object> orderStatusToolResult = new LinkedHashMap<>();
        orderStatusToolResult.put("found", true);
        orderStatusToolResult.put("order_id", order.getId());
        orderStatusToolResult.put("status", order.getStatus().name());
        orderStatusToolResult.put("payment_status", order.getPaymentStatus().name());
        orderStatusToolResult.put("dispatch_status", order.getDispatchStatus().name());
        orderStatusToolResult.put("total", order.getTotal());
        orderStatusToolResult.put("rider_id", order.getRiderId());
        orderStatusToolResult.put("surge_multiplier", order.getSurgeMultiplier());
        orderStatusToolResult.put("batch_id", order.getBatchId());
        toolCalls.add(new Dtos.SupportToolCall(
                "get_order_status", Map.of("order_id", orderId), orderStatusToolResult));

        // Tool 2: get_rider_location_and_eta
        Instant now = Instant.now();
        LocationStore.RiderLocation riderLoc = order.getRiderId() != null
                ? locationStore.getLatest(order.getRiderId()).orElse(null)
                : null;
        boolean riderOnline = order.getRiderId() != null && locationStore.isOnline(order.getRiderId(), now);
        GeoService.EtaEstimate eta = geoService.estimateOrderEta(order, riderLoc);

        Map<String, Object> locResult = new LinkedHashMap<>();
        locResult.put("rider_assigned", order.getRiderId() != null);
        locResult.put("rider_id", order.getRiderId());
        locResult.put("rider_online", riderOnline);
        if (riderLoc != null) {
            locResult.put("lat", riderLoc.lat());
            locResult.put("lng", riderLoc.lng());
            locResult.put("seconds_since_last_ping", Duration.between(riderLoc.lastSeenAt(), now).getSeconds());
        }
        locResult.put("eta_seconds", eta.etaSeconds());
        locResult.put("eta_minutes", eta.etaMinutes());
        locResult.put("distance_remaining_km", eta.distanceRemainingKm());
        locResult.put("leg", eta.leg());
        toolCalls.add(new Dtos.SupportToolCall(
                "get_rider_location_and_eta", Map.of("order_id", orderId), locResult));

        // Tool 3: get_dispatch_history
        List<DispatchOfferEntity> offers = offerRepository.findByOrderIdOrderByCreatedAtAsc(orderId);
        long expiredOffers = offers.stream().filter(o -> o.getStatus() == OfferStatus.EXPIRED).count();
        long rejectedOffers = offers.stream().filter(o -> o.getStatus() == OfferStatus.REJECTED).count();
        Map<String, Object> dispatchResult = Map.of(
                "total_offers", offers.size(),
                "expired_offers", expiredOffers,
                "rejected_offers", rejectedOffers,
                "dispatch_status", order.getDispatchStatus().name(),
                "surge_multiplier", order.getSurgeMultiplier()
        );
        toolCalls.add(new Dtos.SupportToolCall(
                "get_dispatch_history", Map.of("order_id", orderId), dispatchResult));

        // Tool 4: classify_delay_reason
        Dtos.DelayClassification delay = classifyDelay(order, offers, riderOnline, riderLoc, now);
        toolCalls.add(new Dtos.SupportToolCall(
                "classify_delay_reason", Map.of("order_id", orderId), delay));

        String answer = synthesizeGroundedAnswer(req.question(), order, eta, riderOnline, offers.size(), expiredOffers, delay);

        return new Dtos.SupportAskResponse(
                order.getId(),
                answer,
                order.getStatus().name(),
                delay,
                true,
                "tool_grounded",
                toolCalls
        );
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> classifyActiveDelaysForOps() {
        Instant now = Instant.now();
        List<OrderEntity> active = orderRepository.findByStatusIn(
                List.of(OrderStatus.PLACED, OrderStatus.ACCEPTED, OrderStatus.READY, OrderStatus.PICKED_UP));
        List<Map<String, Object>> results = new ArrayList<>();
        for (OrderEntity order : active) {
            List<DispatchOfferEntity> offers = offerRepository.findByOrderIdOrderByCreatedAtAsc(order.getId());
            LocationStore.RiderLocation loc = order.getRiderId() != null
                    ? locationStore.getLatest(order.getRiderId()).orElse(null)
                    : null;
            boolean online = order.getRiderId() != null && locationStore.isOnline(order.getRiderId(), now);
            Dtos.DelayClassification delay = classifyDelay(order, offers, online, loc, now);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("order_id", order.getId());
            row.put("status", order.getStatus().name());
            row.put("dispatch_status", order.getDispatchStatus().name());
            row.put("payment_status", order.getPaymentStatus().name());
            row.put("rider_id", order.getRiderId());
            row.put("category", delay.category());
            row.put("severity", delay.severity());
            row.put("summary", delay.summary());
            row.put("age_seconds", delay.ageSeconds());
            results.add(row);
        }
        return results;
    }

    private Dtos.DelayClassification classifyDelay(OrderEntity order,
                                                   List<DispatchOfferEntity> offers,
                                                   boolean riderOnline,
                                                   LocationStore.RiderLocation riderLoc,
                                                   Instant now) {
        long ageSec = Math.max(0, Duration.between(order.getCreatedAt(), now).getSeconds());
        long expired = offers.stream().filter(o -> o.getStatus() == OfferStatus.EXPIRED).count();

        if (order.getStatus() == OrderStatus.DELIVERED) {
            return new Dtos.DelayClassification("DELIVERED", "NONE", "Order has been delivered.", ageSec);
        }
        if (order.getStatus() == OrderStatus.CANCELLED) {
            String reason = order.getCancellationReason() != null ? ": " + order.getCancellationReason() : "";
            return new Dtos.DelayClassification("CANCELLED", "NONE", "Order was cancelled" + reason + ".", ageSec);
        }
        if (order.getStatus() == OrderStatus.PLACED) {
            if (order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
                return new Dtos.DelayClassification("PAYMENT_PENDING", "MEDIUM",
                        "Payment is currently " + order.getPaymentStatus() + "; the restaurant can accept once payment succeeds.", ageSec);
            }
            if (ageSec > 180) {
                return new Dtos.DelayClassification("RESTAURANT_ACCEPTANCE_DELAY", "HIGH",
                        "Payment succeeded, waiting over 3 minutes for restaurant acceptance.", ageSec);
            }
            return new Dtos.DelayClassification("ON_TRACK", "LOW", "Order placed and awaiting restaurant acceptance.", ageSec);
        }
        if (order.getStatus() == OrderStatus.ACCEPTED) {
            long prepSec = order.getAcceptedAt() != null ? Duration.between(order.getAcceptedAt(), now).getSeconds() : 0;
            if (prepSec > 900) {
                return new Dtos.DelayClassification("KITCHEN_PREP_DELAY", "HIGH",
                        "Restaurant has been preparing this order for over " + (prepSec / 60) + " minutes.", ageSec);
            }
            return new Dtos.DelayClassification("ON_TRACK", "LOW", "Restaurant is preparing your order.", ageSec);
        }
        if (order.getStatus() == OrderStatus.READY) {
            if (order.getRiderId() == null) {
                if (expired > 0) {
                    return new Dtos.DelayClassification("DISPATCH_TIMEOUT_NO_RIDER", "HIGH",
                            expired + " dispatch offer(s) timed out while assigning a rider.", ageSec);
                }
                if (order.getSurgeMultiplier() >= 1.35) {
                    return new Dtos.DelayClassification("HIGH_DEMAND_SURGE", "MEDIUM",
                            "High local demand (surge " + order.getSurgeMultiplier() + "x) while locating an available rider.", ageSec);
                }
                if (order.getDispatchStatus() == DispatchStatus.NO_RIDER) {
                    return new Dtos.DelayClassification("NO_AVAILABLE_RIDER", "HIGH",
                            "No online rider with available capacity is currently nearby.", ageSec);
                }
                return new Dtos.DelayClassification("ON_TRACK", "LOW", "Food is ready; dispatch is actively assigning a rider.", ageSec);
            }
            if (!riderOnline) {
                return new Dtos.DelayClassification("RIDER_OFFLINE", "HIGH",
                        "Assigned rider " + order.getRiderId() + " has not pinged recently and appears offline.", ageSec);
            }
            long waitSec = order.getAssignedAt() != null ? Duration.between(order.getAssignedAt(), now).getSeconds() : 0;
            if (waitSec > 480) {
                return new Dtos.DelayClassification("PICKUP_WAIT_DELAY", "MEDIUM",
                        "Rider " + order.getRiderId() + " was assigned " + (waitSec / 60) + " minutes ago and has not picked up yet.", ageSec);
            }
            return new Dtos.DelayClassification("ON_TRACK", "LOW",
                    "Rider " + order.getRiderId() + " is heading to pick up your order.", ageSec);
        }
        // PICKED_UP
        if (!riderOnline) {
            return new Dtos.DelayClassification("RIDER_OFFLINE", "HIGH",
                    "Assigned rider " + order.getRiderId() + " has gone silent for over 60 seconds during transit.", ageSec);
        }
        long transitSec = order.getPickedUpAt() != null ? Duration.between(order.getPickedUpAt(), now).getSeconds() : 0;
        if (transitSec > 1800) {
            return new Dtos.DelayClassification("TRANSIT_DELAY", "HIGH",
                    "Order has been in transit for " + (transitSec / 60) + " minutes.", ageSec);
        }
        return new Dtos.DelayClassification("ON_TRACK", "LOW",
                "Rider " + order.getRiderId() + " is on the way to your dropoff location.", ageSec);
    }

    private String synthesizeGroundedAnswer(String question,
                                            OrderEntity order,
                                            GeoService.EtaEstimate eta,
                                            boolean riderOnline,
                                            int totalOffers,
                                            long expiredOffers,
                                            Dtos.DelayClassification delay) {
        StringBuilder sb = new StringBuilder();
        sb.append("Order ").append(order.getId())
          .append(" is currently ").append(order.getStatus().name())
          .append(" (payment: ").append(order.getPaymentStatus().name())
          .append(", dispatch: ").append(order.getDispatchStatus().name()).append("). ");

        if (order.getStatus() == OrderStatus.DELIVERED) {
            sb.append("It has already been delivered.");
            return sb.toString();
        }
        if (order.getStatus() == OrderStatus.CANCELLED) {
            sb.append(delay.summary());
            return sb.toString();
        }

        if (order.getRiderId() != null) {
            sb.append("Assigned rider: ").append(order.getRiderId())
              .append(riderOnline ? " (online). " : " (currently offline / silent >60s). ");
        } else if (totalOffers > 0) {
            sb.append("Dispatch has sent ").append(totalOffers).append(" offer(s)");
            if (expiredOffers > 0) {
                sb.append(" (").append(expiredOffers).append(" timed out)");
            }
            sb.append(". ");
        }

        sb.append("Estimated ETA: ").append(eta.etaMinutes()).append(" min (")
          .append(eta.distanceRemainingKm()).append(" km remaining). ");

        String q = question.toLowerCase(Locale.ROOT);
        if (q.contains("late") || q.contains("delay") || q.contains("slow") || q.contains("why") || !"ON_TRACK".equals(delay.category())) {
            sb.append("Reason [").append(delay.category()).append("]: ").append(delay.summary());
        } else {
            sb.append("Status assessment: ").append(delay.summary());
        }
        return sb.toString();
    }
}
