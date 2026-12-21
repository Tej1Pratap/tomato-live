package com.tomato.live.service;

import com.tomato.live.domain.OrderEntity;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.PaymentStatus;
import com.tomato.live.error.ApiException;
import com.tomato.live.security.ActorPrincipal;
import com.tomato.live.security.Role;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

@Component
public class OrderStateMachine {
    private static final Map<OrderStatus, Set<OrderStatus>> ALLOWED_TRANSITIONS = new EnumMap<>(OrderStatus.class);

    static {
        ALLOWED_TRANSITIONS.put(OrderStatus.PLACED, EnumSet.of(OrderStatus.ACCEPTED, OrderStatus.CANCELLED));
        ALLOWED_TRANSITIONS.put(OrderStatus.ACCEPTED, EnumSet.of(OrderStatus.READY, OrderStatus.CANCELLED));
        ALLOWED_TRANSITIONS.put(OrderStatus.READY, EnumSet.of(OrderStatus.PICKED_UP, OrderStatus.CANCELLED));
        ALLOWED_TRANSITIONS.put(OrderStatus.PICKED_UP, EnumSet.of(OrderStatus.DELIVERED));
        ALLOWED_TRANSITIONS.put(OrderStatus.DELIVERED, EnumSet.noneOf(OrderStatus.class));
        ALLOWED_TRANSITIONS.put(OrderStatus.CANCELLED, EnumSet.noneOf(OrderStatus.class));
    }

    public void validateTransition(OrderEntity order, OrderStatus target, ActorPrincipal actor) {
        OrderStatus current = order.getStatus();
        Set<OrderStatus> allowed = ALLOWED_TRANSITIONS.getOrDefault(current, Set.of());
        if (!allowed.contains(target)) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "INVALID_STATE_TRANSITION",
                    "Cannot transition order from " + current + " to " + target,
                    Map.of("from", current.name(), "to", target.name(), "allowed", allowed.stream().map(Enum::name).toList())
            );
        }

        // Role & ownership enforcement
        Role role = actor.role();
        switch (target) {
            case ACCEPTED -> {
                if (role != Role.ADMIN && !(role == Role.RESTAURANT && order.getRestaurantId().equals(actor.id()))) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only the owning restaurant or admin can accept an order");
                }
                if (order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
                    throw new ApiException(
                            HttpStatus.CONFLICT,
                            "PAYMENT_REQUIRED",
                            "Order cannot be accepted before payment succeeds",
                            Map.of("payment_status", order.getPaymentStatus().name())
                    );
                }
            }
            case READY -> {
                if (role != Role.ADMIN && !(role == Role.RESTAURANT && order.getRestaurantId().equals(actor.id()))) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only the owning restaurant or admin can mark an order READY");
                }
            }
            case PICKED_UP -> {
                if (role != Role.ADMIN && !(role == Role.RIDER && actor.id().equals(order.getRiderId()))) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only the assigned rider or admin can mark an order PICKED_UP");
                }
                if (order.getRiderId() == null) {
                    throw new ApiException(HttpStatus.CONFLICT, "RIDER_NOT_ASSIGNED", "Order has no assigned rider yet");
                }
            }
            case DELIVERED -> {
                if (role != Role.ADMIN && !(role == Role.RIDER && actor.id().equals(order.getRiderId()))) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only the assigned rider or admin can mark an order DELIVERED");
                }
            }
            case CANCELLED -> {
                if (role == Role.ADMIN) {
                    return;
                }
                if (role == Role.RESTAURANT && order.getRestaurantId().equals(actor.id())) {
                    return;
                }
                if (role == Role.CUSTOMER && order.getCustomerId().equals(actor.id())
                        && (current == OrderStatus.PLACED || current == OrderStatus.ACCEPTED)) {
                    return;
                }
                throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not allowed to cancel this order in status " + current);
            }
            default -> throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATE_TRANSITION", "Unsupported target status");
        }
    }
}
