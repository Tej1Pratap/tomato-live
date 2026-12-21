package com.tomato.live.service;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Comparator;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Decoupled async dispatch queue (surge- and wait-time-prioritized).
 * HTTP requests enqueue a DispatchJob and return immediately; background workers consume it.
 *
 * Production swap path: replace with Redis Streams / RabbitMQ / Kafka.
 */
@Service
public class DispatchQueue {

    public record DispatchJob(
            String orderId,
            int attempt,
            double priorityScore,
            Instant enqueuedAt
    ) {}

    private final PriorityBlockingQueue<DispatchJob> queue = new PriorityBlockingQueue<>(
            256,
            Comparator.comparingDouble(DispatchJob::priorityScore)
                    .thenComparing(DispatchJob::enqueuedAt)
    );
    private final Set<String> inFlightKeys = ConcurrentHashMap.newKeySet();

    public void enqueue(String orderId, int attempt, double surgeMultiplier) {
        // Lower score = higher priority: surge orders & retries go first
        double priority = (10.0 / Math.max(1.0, surgeMultiplier)) - Math.min(5.0, attempt * 0.5);
        enqueueJob(new DispatchJob(orderId, attempt, priority, Instant.now()));
    }

    public void enqueueJob(DispatchJob job) {
        String key = job.orderId() + ":" + job.attempt();
        if (inFlightKeys.add(key)) {
            queue.offer(job);
        }
    }

    public DispatchJob poll(long timeout, TimeUnit unit) throws InterruptedException {
        DispatchJob job = queue.poll(timeout, unit);
        if (job != null) {
            inFlightKeys.remove(job.orderId() + ":" + job.attempt());
        }
        return job;
    }

    public int depth() {
        return queue.size();
    }
}
