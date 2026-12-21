package com.tomato.live.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;

@Service
public class RealtimeHub {
    private static final Logger log = LoggerFactory.getLogger(RealtimeHub.class);

    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, CopyOnWriteArraySet<SseEmitter>> sseByOrder = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArraySet<WebSocketSession>> wsByOrder = new ConcurrentHashMap<>();

    public RealtimeHub(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public SseEmitter subscribeSse(String orderId, Object initialSnapshot) {
        SseEmitter emitter = new SseEmitter(0L); // no idle timeout; heartbeat keeps proxies open
        sseByOrder.computeIfAbsent(orderId, k -> new CopyOnWriteArraySet<>()).add(emitter);

        Runnable cleanup = () -> removeSse(orderId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        if (initialSnapshot != null) {
            sendSse(orderId, emitter, "snapshot", initialSnapshot);
        }
        return emitter;
    }

    public void registerWs(String orderId, WebSocketSession session, Object initialSnapshot) {
        wsByOrder.computeIfAbsent(orderId, k -> new CopyOnWriteArraySet<>()).add(session);
        if (initialSnapshot != null) {
            sendWs(orderId, session, "snapshot", initialSnapshot);
        }
    }

    public void removeWs(String orderId, WebSocketSession session) {
        Set<WebSocketSession> sessions = wsByOrder.get(orderId);
        if (sessions != null) {
            sessions.remove(session);
            if (sessions.isEmpty()) {
                wsByOrder.remove(orderId, sessions);
            }
        }
    }

    public void publishAfterCommit(String orderId, String eventType, Object payload) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publish(orderId, eventType, payload);
                }
            });
        } else {
            publish(orderId, eventType, payload);
        }
    }

    public void publish(String orderId, String eventType, Object payload) {
        Set<SseEmitter> emitters = sseByOrder.get(orderId);
        if (emitters != null && !emitters.isEmpty()) {
            for (SseEmitter emitter : emitters) {
                sendSse(orderId, emitter, eventType, payload);
            }
        }
        Set<WebSocketSession> sessions = wsByOrder.get(orderId);
        if (sessions != null && !sessions.isEmpty()) {
            for (WebSocketSession session : sessions) {
                sendWs(orderId, session, eventType, payload);
            }
        }
    }

    @Scheduled(fixedDelayString = "${tomato.sse-heartbeat-interval-ms:15000}")
    public void sendHeartbeats() {
        for (var entry : sseByOrder.entrySet()) {
            String orderId = entry.getKey();
            for (SseEmitter emitter : entry.getValue()) {
                try {
                    emitter.send(SseEmitter.event().comment("keep-alive"));
                } catch (Exception ex) {
                    removeSse(orderId, emitter);
                }
            }
        }
    }

    public int activeSseConnections() {
        return sseByOrder.values().stream().mapToInt(Set::size).sum();
    }

    public int activeWsConnections() {
        return wsByOrder.values().stream().mapToInt(Set::size).sum();
    }

    private void removeSse(String orderId, SseEmitter emitter) {
        Set<SseEmitter> set = sseByOrder.get(orderId);
        if (set != null) {
            set.remove(emitter);
            if (set.isEmpty()) {
                sseByOrder.remove(orderId, set);
            }
        }
    }

    private void sendSse(String orderId, SseEmitter emitter, String eventType, Object payload) {
        try {
            String json = objectMapper.writeValueAsString(payload);
            emitter.send(SseEmitter.event().name(eventType).data(json));
        } catch (Exception ex) {
            log.debug("Closing dead SSE emitter for order {}", orderId);
            removeSse(orderId, emitter);
            try {
                emitter.complete();
            } catch (Exception ignored) {
            }
        }
    }

    private void sendWs(String orderId, WebSocketSession session, String eventType, Object payload) {
        if (!session.isOpen()) {
            removeWs(orderId, session);
            return;
        }
        try {
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("event", eventType);
            envelope.put("data", payload);
            String json = objectMapper.writeValueAsString(envelope);
            synchronized (session) {
                session.sendMessage(new TextMessage(json));
            }
        } catch (IOException ex) {
            removeWs(orderId, session);
        }
    }
}
