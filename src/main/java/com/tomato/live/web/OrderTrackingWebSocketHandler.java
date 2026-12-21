package com.tomato.live.web;

import com.tomato.live.domain.OrderEntity;
import com.tomato.live.repository.OrderRepository;
import com.tomato.live.security.ActorPrincipal;
import com.tomato.live.security.JwtService;
import com.tomato.live.service.OrderService;
import com.tomato.live.service.RealtimeHub;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.util.Optional;

@Component
public class OrderTrackingWebSocketHandler extends TextWebSocketHandler {
    private final JwtService jwtService;
    private final OrderRepository orderRepository;
    private final OrderService orderService;
    private final RealtimeHub realtimeHub;

    public OrderTrackingWebSocketHandler(JwtService jwtService,
                                         OrderRepository orderRepository,
                                         OrderService orderService,
                                         RealtimeHub realtimeHub) {
        this.jwtService = jwtService;
        this.orderRepository = orderRepository;
        this.orderService = orderService;
        this.realtimeHub = realtimeHub;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        URI uri = session.getUri();
        if (uri == null) {
            session.close(CloseStatus.BAD_DATA);
            return;
        }
        String path = uri.getPath(); // /ws/orders/{id}/track
        String[] segments = path.split("/");
        if (segments.length < 4) {
            session.close(CloseStatus.BAD_DATA);
            return;
        }
        String orderId = segments[3];
        String token = UriComponentsBuilder.fromUri(uri).build().getQueryParams().getFirst("token");
        if (token == null || token.isBlank()) {
            session.close(CloseStatus.POLICY_VIOLATION.withReason("Missing token query param"));
            return;
        }
        Optional<ActorPrincipal> principalOpt = jwtService.parseToken(token);
        if (principalOpt.isEmpty()) {
            session.close(CloseStatus.POLICY_VIOLATION.withReason("Invalid token"));
            return;
        }
        Optional<OrderEntity> orderOpt = orderRepository.findById(orderId);
        if (orderOpt.isEmpty()) {
            session.close(CloseStatus.POLICY_VIOLATION.withReason("Order not found"));
            return;
        }
        try {
            orderService.ensureCanView(orderOpt.get(), principalOpt.get());
        } catch (Exception ex) {
            session.close(CloseStatus.POLICY_VIOLATION.withReason("Forbidden"));
            return;
        }
        session.getAttributes().put("orderId", orderId);
        realtimeHub.registerWs(orderId, session, orderService.toResponse(orderOpt.get()));
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        Object orderId = session.getAttributes().get("orderId");
        if (orderId != null) {
            realtimeHub.removeWs(orderId.toString(), session);
        }
    }
}
