package com.tomato.live.service;

import org.springframework.stereotype.Service;

import java.util.concurrent.atomic.AtomicLong;

@Service
public class MetricsService {
    public final AtomicLong ordersCreated = new AtomicLong();
    public final AtomicLong idempotentReplays = new AtomicLong();
    public final AtomicLong locationPings = new AtomicLong();
    public final AtomicLong offersCreated = new AtomicLong();
    public final AtomicLong offersAccepted = new AtomicLong();
    public final AtomicLong offersExpired = new AtomicLong();
    public final AtomicLong offersRejected = new AtomicLong();
    public final AtomicLong batchedAssignments = new AtomicLong();
    public final AtomicLong webhookAccepted = new AtomicLong();
    public final AtomicLong webhookRejected = new AtomicLong();
    public final AtomicLong webhookDuplicates = new AtomicLong();
    public final AtomicLong doubleAssignPrevented = new AtomicLong();
    public final AtomicLong capacityBlocked = new AtomicLong();
    public final AtomicLong rateLimited = new AtomicLong();
}
