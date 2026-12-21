package com.tomato.live.web;

import com.tomato.live.domain.OrderEntity;
import com.tomato.live.error.ApiException;
import com.tomato.live.repository.OrderRepository;
import com.tomato.live.security.ActorPrincipal;
import com.tomato.live.service.OrderService;
import com.tomato.live.service.RealtimeHub;
import com.tomato.live.web.dto.Dtos;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Orders", description = "Order lifecycle, idempotent creation, and live SSE tracking")
public class OrderController {
    private final OrderService orderService;
    private final OrderRepository orderRepository;
    private final RealtimeHub realtimeHub;

    public OrderController(OrderService orderService, OrderRepository orderRepository, RealtimeHub realtimeHub) {
        this.orderService = orderService;
        this.orderRepository = orderRepository;
        this.realtimeHub = realtimeHub;
    }

    @PostMapping
    @Operation(summary = "Create an order (requires Idempotency-Key header)")
    public ResponseEntity<Dtos.OrderResponse> createOrder(
            @Parameter(description = "Unique client-supplied idempotency key", required = true)
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody Dtos.CreateOrderRequest req,
            @AuthenticationPrincipal ActorPrincipal principal) {
        OrderService.CreateOrderResult result = orderService.createOrder(req, idempotencyKey, principal);
        HttpStatus status = result.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
        return ResponseEntity.status(status)
                .header("Idempotency-Replayed", String.valueOf(result.replayed()))
                .body(result.order());
    }

    @GetMapping
    @Operation(summary = "List orders visible to the authenticated actor")
    public List<Dtos.OrderResponse> listOrders(@AuthenticationPrincipal ActorPrincipal principal) {
        return orderService.listOrders(principal);
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get order details including status, total, rider snapshot, and ETA")
    public Dtos.OrderResponse getOrder(@PathVariable String id,
                                       @AuthenticationPrincipal ActorPrincipal principal) {
        return orderService.getOrder(id, principal);
    }

    @PostMapping("/{id}/status")
    @Operation(summary = "Transition order status according to the order state machine and RBAC rules")
    public Dtos.OrderResponse updateStatus(@PathVariable String id,
                                           @Valid @RequestBody Dtos.OrderStatusUpdateRequest req,
                                           @AuthenticationPrincipal ActorPrincipal principal) {
        return orderService.updateStatus(id, req, principal);
    }

    @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Subscribe to real-time SSE tracking events (status, rider_assigned, location, ETA)")
    public SseEmitter trackOrder(@PathVariable String id,
                                 @AuthenticationPrincipal ActorPrincipal principal,
                                 HttpServletResponse response) {
        OrderEntity order = orderRepository.findById(id)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));
        orderService.ensureCanView(order, principal);
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        Dtos.OrderResponse snapshot = orderService.toResponse(order);
        return realtimeHub.subscribeSse(id, snapshot);
    }
}
