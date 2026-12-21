package com.tomato.live.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.config.AppProperties;
import com.tomato.live.error.GlobalExceptionHandler;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bonus feature: Sliding-window rate limiter with standard X-RateLimit-* headers.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RateLimitFilter extends OncePerRequestFilter {
    private static final long WINDOW_MS = 60_000L;

    private final AppProperties properties;
    private final ObjectMapper objectMapper;
    private final MetricsService metrics;
    private final ConcurrentHashMap<String, Deque<Long>> buckets = new ConcurrentHashMap<>();

    public RateLimitFilter(AppProperties properties, ObjectMapper objectMapper, MetricsService metrics) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.metrics = metrics;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!properties.rateLimitEnabled()) return true;
        String path = request.getRequestURI();
        return path.startsWith("/docs")
                || path.startsWith("/swagger-ui")
                || path.startsWith("/openapi.json")
                || path.startsWith("/v3/api-docs")
                || path.equals("/health")
                || path.equals("/ready")
                || path.endsWith("/track");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        boolean isLocation = request.getRequestURI().endsWith("/location");
        int limit = isLocation ? properties.rateLimitLocationPerMinute() : properties.rateLimitRequestsPerMinute();
        String clientKey = resolveClientKey(request) + (isLocation ? ":loc" : ":api");

        long now = System.currentTimeMillis();
        Deque<Long> timestamps = buckets.computeIfAbsent(clientKey, k -> new ArrayDeque<>());
        boolean allowed;
        int remaining;
        long resetSec;

        synchronized (timestamps) {
            long cutoff = now - WINDOW_MS;
            while (!timestamps.isEmpty() && timestamps.peekFirst() <= cutoff) {
                timestamps.pollFirst();
            }
            if (timestamps.size() < limit) {
                timestamps.addLast(now);
                allowed = true;
                remaining = Math.max(0, limit - timestamps.size());
                resetSec = (now + WINDOW_MS) / 1000L;
            } else {
                allowed = false;
                remaining = 0;
                resetSec = (timestamps.peekFirst() + WINDOW_MS) / 1000L;
            }
        }

        response.setHeader("X-RateLimit-Limit", String.valueOf(limit));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(remaining));
        response.setHeader("X-RateLimit-Reset", String.valueOf(resetSec));

        if (!allowed) {
            metrics.rateLimited.incrementAndGet();
            long retryAfter = Math.max(1, resetSec - (now / 1000L));
            response.setHeader("Retry-After", String.valueOf(retryAfter));
            response.setStatus(429);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            objectMapper.writeValue(response.getOutputStream(),
                    GlobalExceptionHandler.errorBody("RATE_LIMIT_EXCEEDED", "Too many requests; retry later",
                            Map.of("limit_per_minute", limit, "retry_after_seconds", retryAfter)));
            return;
        }

        filterChain.doFilter(request, response);
    }

    private String resolveClientKey(HttpServletRequest request) {
        String auth = request.getHeader("Authorization");
        if (auth != null && auth.startsWith("Bearer ") && auth.length() > 16) {
            return "tok:" + Integer.toHexString(auth.hashCode());
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return "ip:" + forwarded.split(",")[0].trim();
        }
        return "ip:" + request.getRemoteAddr();
    }
}
