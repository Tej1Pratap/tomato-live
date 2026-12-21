package com.tomato.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.domain.DispatchOfferEntity;
import com.tomato.live.domain.OfferStatus;
import com.tomato.live.domain.OrderEntity;
import com.tomato.live.domain.OrderStatus;
import com.tomato.live.domain.RiderEntity;
import com.tomato.live.repository.DispatchOfferRepository;
import com.tomato.live.repository.OrderRepository;
import com.tomato.live.repository.RiderRepository;
import com.tomato.live.service.LocationStore;
import com.tomato.live.service.PaymentWebhookService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;
import org.springframework.test.context.support.DirtiesContextBeforeModesTestExecutionListener;
import org.springframework.test.context.support.DirtiesContextTestExecutionListener;
import org.springframework.test.context.web.ServletTestExecutionListener;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestExecutionListeners(listeners = {
        ServletTestExecutionListener.class,
        DirtiesContextBeforeModesTestExecutionListener.class,
        DependencyInjectionTestExecutionListener.class,
        DirtiesContextTestExecutionListener.class
})
class TomatoLiveIntegrationTests {

    private static final String WEBHOOK_SECRET = "whsec_aiopen_r2_test";

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired OrderRepository orderRepository;
    @Autowired RiderRepository riderRepository;
    @Autowired DispatchOfferRepository offerRepository;
    @Autowired LocationStore locationStore;

    private JsonNode createEvalActors(int riders, int restaurants, int customers, double lat, double lng, int capacity) throws Exception {
        Map<String, Object> body = Map.of(
                "riders", riders,
                "restaurants", restaurants,
                "customers", customers,
                "near", Map.of("lat", lat, "lng", lng),
                "rider_capacity", capacity
        );
        MvcResult res = mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString());
    }

    private JsonNode createOrder(String customerToken, String restaurantId, String idempotencyKey, double dropLat, double dropLng) throws Exception {
        Map<String, Object> body = Map.of(
                "restaurant_id", restaurantId,
                "items", List.of(Map.of("name", "Margherita Pizza", "quantity", 2, "unit_price", 250.0)),
                "dropoff", Map.of("lat", dropLat, "lng", dropLng)
        );
        MvcResult res = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.total").value(500.0))
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString());
    }

    private void payOrder(String orderId, double amount, String eventId) throws Exception {
        String raw = objectMapper.writeValueAsString(Map.of(
                "id", eventId,
                "type", "payment.succeeded",
                "data", Map.of("order_id", orderId, "amount", amount)
        ));
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String sig = PaymentWebhookService.computeSignatureHex(WEBHOOK_SECRET, ts, raw.getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + ts + ",v1=" + sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(raw))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.payment_status").value("SUCCEEDED"));
    }

    private void updateStatus(String token, String orderId, String status) throws Exception {
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("status", status))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(status));
    }

    private JsonNode waitForOffer(String riderId, String riderToken, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            MvcResult res = mockMvc.perform(get("/api/riders/" + riderId + "/offers")
                            .header("Authorization", "Bearer " + riderToken))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode node = objectMapper.readTree(res.getResponse().getContentAsString());
            if (node.get("offers").size() > 0) {
                return node.get("offers").get(0);
            }
            Thread.sleep(60);
        }
        return null;
    }

    @Test
    void testAuthRolesAndConsistentErrorFormat() throws Exception {
        // Missing auth token -> 401 consistent error format
        mockMvc.perform(get("/api/orders/ord_missing"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.error.message").isNotEmpty());

        // Register customer + duplicate email -> 409
        String email = "alice_" + UUID.randomUUID().toString().substring(0, 8) + "@tomato.test";
        Map<String, Object> reg = Map.of(
                "name", "Alice",
                "email", email,
                "password", "secret123",
                "role", "customer"
        );
        MvcResult regRes = mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(reg)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.token").isNotEmpty())
                .andReturn();
        String custToken = objectMapper.readTree(regRes.getResponse().getContentAsString()).get("token").asText();

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(reg)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("EMAIL_EXISTS"));

        // Invalid payload -> 422 consistent error format
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + custToken)
                        .header("Idempotency-Key", "k1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
    }

    @Test
    void testStateMachineIdempotencyAndPaymentGate() throws Exception {
        JsonNode actors = createEvalActors(1, 1, 1, 12.9716, 77.5946, 2);
        String custToken = actors.get("customers").get(0).get("token").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        String restId = actors.get("restaurants").get(0).get("id").asText();
        String riderToken = actors.get("riders").get(0).get("token").asText();
        String riderId = actors.get("riders").get(0).get("id").asText();

        // Missing Idempotency-Key -> 400
        Map<String, Object> reqBody = Map.of(
                "restaurant_id", restId,
                "items", List.of(Map.of("name", "Pasta", "quantity", 1, "unit_price", 300.0)),
                "dropoff", Map.of("lat", 12.98, "lng", 77.60)
        );
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + custToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(reqBody)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("MISSING_IDEMPOTENCY_KEY"));

        // Idempotent order creation
        String idemKey = "idem-" + UUID.randomUUID();
        MvcResult first = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + custToken)
                        .header("Idempotency-Key", idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(reqBody)))
                .andExpect(status().isCreated())
                .andReturn();
        String orderId = objectMapper.readTree(first.getResponse().getContentAsString()).get("id").asText();

        MvcResult replay = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + custToken)
                        .header("Idempotency-Key", idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(reqBody)))
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotency-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(orderId))
                .andReturn();
        assertThat(replay.getResponse().getContentAsString()).contains(orderId);

        // Same key with different payload -> 409
        Map<String, Object> diffBody = Map.of(
                "restaurant_id", restId,
                "items", List.of(Map.of("name", "Different", "quantity", 3, "unit_price", 999.0)),
                "dropoff", Map.of("lat", 12.98, "lng", 77.60)
        );
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + custToken)
                        .header("Idempotency-Key", idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(diffBody)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_KEY_REUSED"));

        // Cannot accept BEFORE payment -> 409 PAYMENT_REQUIRED
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_REQUIRED"));

        // Illegal jump PLACED -> READY -> 409
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("INVALID_STATE_TRANSITION"));

        // Forged webhook -> 401
        String payload = objectMapper.writeValueAsString(Map.of(
                "id", "evt_" + UUID.randomUUID(),
                "type", "payment.succeeded",
                "data", Map.of("order_id", orderId, "amount", 300.0)
        ));
        String ts = String.valueOf(Instant.now().getEpochSecond());
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + ts + ",v1=deadbeef")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVALID_SIGNATURE"));

        // Stale replay timestamp -> 401
        String staleTs = String.valueOf(Instant.now().getEpochSecond() - 600);
        String staleSig = PaymentWebhookService.computeSignatureHex(WEBHOOK_SECRET, staleTs, payload.getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + staleTs + ",v1=" + staleSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("STALE_WEBHOOK_TIMESTAMP"));

        // Valid signed webhook succeeds, duplicate event is ignored idempotently
        String validSig = PaymentWebhookService.computeSignatureHex(WEBHOOK_SECRET, ts, payload.getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + ts + ",v1=" + validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(false));

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + ts + ",v1=" + validSig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.duplicate").value(true));

        // Now legal lifecycle succeeds: ACCEPTED -> READY -> offer -> accept -> PICKED_UP -> DELIVERED
        updateStatus(restToken, orderId, "ACCEPTED");
        // Customer cannot mark READY
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + custToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isForbidden());

        updateStatus(restToken, orderId, "READY");
        JsonNode offer = waitForOffer(riderId, riderToken, 5000);
        assertThat(offer).isNotNull();
        String offerId = offer.get("offer_id").asText();

        mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offerId + "/accept")
                        .header("Authorization", "Bearer " + riderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));

        updateStatus(riderToken, orderId, "PICKED_UP");
        updateStatus(riderToken, orderId, "DELIVERED");

        // Cannot cancel DELIVERED -> 409
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"CANCELLED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("INVALID_STATE_TRANSITION"));
    }

    @Test
    void testConcurrentOfferAcceptProducesExactlyOneWinner() throws Exception {
        JsonNode actors = createEvalActors(1, 1, 1, 13.05, 77.60, 2);
        String custToken = actors.get("customers").get(0).get("token").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        String restId = actors.get("restaurants").get(0).get("id").asText();
        String riderToken = actors.get("riders").get(0).get("token").asText();
        String riderId = actors.get("riders").get(0).get("id").asText();

        JsonNode order = createOrder(custToken, restId, "race-" + UUID.randomUUID(), 13.06, 77.61);
        String orderId = order.get("id").asText();
        payOrder(orderId, 500.0, "evt_" + UUID.randomUUID());
        updateStatus(restToken, orderId, "ACCEPTED");
        updateStatus(restToken, orderId, "READY");

        JsonNode offer = waitForOffer(riderId, riderToken, 5000);
        assertThat(offer).isNotNull();
        String offerId = offer.get("offer_id").asText();

        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();

        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                try {
                    go.await();
                    int code = mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offerId + "/accept")
                                    .header("Authorization", "Bearer " + riderToken))
                            .andReturn().getResponse().getStatus();
                    if (code == 200) wins.incrementAndGet();
                    else if (code == 409) conflicts.incrementAndGet();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }));
        }
        ready.await(5, TimeUnit.SECONDS);
        go.countDown();
        for (Future<?> f : futures) f.get(15, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(wins.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(threads - 1);

        RiderEntity rider = riderRepository.findById(riderId).orElseThrow();
        assertThat(rider.getActiveOrderCount()).isEqualTo(1);
    }

    @Test
    void testOfferTimeoutEscalatesAndLateAcceptRejected() throws Exception {
        JsonNode actors = createEvalActors(2, 1, 1, 14.00, 78.00, 1);
        String custToken = actors.get("customers").get(0).get("token").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        String restId = actors.get("restaurants").get(0).get("id").asText();
        String r1Id = actors.get("riders").get(0).get("id").asText();
        String r1Token = actors.get("riders").get(0).get("token").asText();
        String r2Id = actors.get("riders").get(1).get("id").asText();
        String r2Token = actors.get("riders").get(1).get("token").asText();

        // Put r1 closest to restaurant, r2 slightly farther
        mockMvc.perform(post("/api/riders/" + r1Id + "/location")
                        .header("Authorization", "Bearer " + r1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":14.0001,\"lng\":78.0001}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/riders/" + r2Id + "/location")
                        .header("Authorization", "Bearer " + r2Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":14.005,\"lng\":78.005}"))
                .andExpect(status().isOk());

        JsonNode order = createOrder(custToken, restId, "timeout-" + UUID.randomUUID(), 14.01, 78.01);
        String orderId = order.get("id").asText();
        payOrder(orderId, 500.0, "evt_" + UUID.randomUUID());
        updateStatus(restToken, orderId, "ACCEPTED");
        updateStatus(restToken, orderId, "READY");

        JsonNode firstOffer = waitForOffer(r1Id, r1Token, 5000);
        assertThat(firstOffer).isNotNull();
        String firstOfferId = firstOffer.get("offer_id").asText();

        // Wait past 2-second test offer timeout -> should escalate to r2
        JsonNode escalatedOffer = waitForOffer(r2Id, r2Token, 6000);
        assertThat(escalatedOffer).isNotNull();
        assertThat(escalatedOffer.get("order_id").asText()).isEqualTo(orderId);

        // Late accept by r1 after timeout MUST be rejected with 409 OFFER_EXPIRED
        mockMvc.perform(post("/api/riders/" + r1Id + "/offers/" + firstOfferId + "/accept")
                        .header("Authorization", "Bearer " + r1Token))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("OFFER_EXPIRED"));

        // r2 accepts cleanly
        mockMvc.perform(post("/api/riders/" + r2Id + "/offers/" + escalatedOffer.get("offer_id").asText() + "/accept")
                        .header("Authorization", "Bearer " + r2Token))
                .andExpect(status().isOk());

        OrderEntity persisted = orderRepository.findById(orderId).orElseThrow();
        assertThat(persisted.getRiderId()).isEqualTo(r2Id);
    }

    @Test
    void testRiderOfflineAfter60Seconds() {
        String staleRider = "rider_stale_" + UUID.randomUUID().toString().substring(0, 8);
        locationStore.updateLocation(staleRider, 12.97, 77.59, 0.0, 20.0, Instant.now().minusSeconds(65));
        assertThat(locationStore.isOnline(staleRider, Instant.now())).isFalse();
        assertThat(locationStore.findNearbyOnline(12.97, 77.59, 5.0, Instant.now()))
                .noneMatch(nr -> nr.location().riderId().equals(staleRider));
    }

    @Test
    void testRouteBatchingAndEtaUpdateAndAiSupportGrounded() throws Exception {
        JsonNode actors = createEvalActors(1, 1, 1, 15.00, 79.00, 2);
        String custToken = actors.get("customers").get(0).get("token").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        String restId = actors.get("restaurants").get(0).get("id").asText();
        String riderId = actors.get("riders").get(0).get("id").asText();
        String riderToken = actors.get("riders").get(0).get("token").asText();

        // Order 1
        JsonNode o1 = createOrder(custToken, restId, "b1-" + UUID.randomUUID(), 15.02, 79.02);
        String o1Id = o1.get("id").asText();
        payOrder(o1Id, 500.0, "evt_" + UUID.randomUUID());
        updateStatus(restToken, o1Id, "ACCEPTED");
        updateStatus(restToken, o1Id, "READY");

        JsonNode offer1 = waitForOffer(riderId, riderToken, 5000);
        assertThat(offer1).isNotNull();
        mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offer1.get("offer_id").asText() + "/accept")
                        .header("Authorization", "Bearer " + riderToken))
                .andExpect(status().isOk());

        // Move rider closer -> verify ETA decreases sensibly
        mockMvc.perform(post("/api/riders/" + riderId + "/location")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":15.00,\"lng\":79.00,\"speed_kmh\":30}"))
                .andExpect(status().isOk());
        updateStatus(riderToken, o1Id, "PICKED_UP");

        double farEta = objectMapper.readTree(
                mockMvc.perform(get("/api/orders/" + o1Id).header("Authorization", "Bearer " + custToken))
                        .andReturn().getResponse().getContentAsString()).get("eta_seconds").asDouble();

        mockMvc.perform(post("/api/riders/" + riderId + "/location")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":15.019,\"lng\":79.019,\"speed_kmh\":30}"))
                .andExpect(status().isOk());

        double nearEta = objectMapper.readTree(
                mockMvc.perform(get("/api/orders/" + o1Id).header("Authorization", "Bearer " + custToken))
                        .andReturn().getResponse().getContentAsString()).get("eta_seconds").asDouble();
        assertThat(nearEta).isLessThan(farEta);

        // Order 2 on same corridor -> batched to same rider (capacity = 2)!
        JsonNode o2 = createOrder(custToken, restId, "b2-" + UUID.randomUUID(), 15.021, 79.021);
        String o2Id = o2.get("id").asText();
        payOrder(o2Id, 500.0, "evt_" + UUID.randomUUID());
        updateStatus(restToken, o2Id, "ACCEPTED");
        updateStatus(restToken, o2Id, "READY");

        JsonNode offer2 = waitForOffer(riderId, riderToken, 5000);
        assertThat(offer2).isNotNull();
        assertThat(offer2.get("batched").asBoolean()).isTrue();
        mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offer2.get("offer_id").asText() + "/accept")
                        .header("Authorization", "Bearer " + riderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.batched").value(true))
                .andExpect(jsonPath("$.active_order_count").value(2));

        // AI Support: grounded answer citing real status PICKED_UP and tool calls
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + custToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("order_id", o1Id, "question", "Where is my order and why is it late?"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PICKED_UP"))
                .andExpect(jsonPath("$.grounded").value(true))
                .andExpect(jsonPath("$.tool_calls.length()").value(4));

        // AI Support: never invents a status for nonexistent order
        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + custToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"order_id\":\"ord_doesnotexist\",\"question\":\"Where is my order?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").doesNotExist())
                .andExpect(jsonPath("$.grounded").value(true));
    }

    @Test
    void testParallelDispatchZeroDoubleAssignment() throws Exception {
        JsonNode actors = createEvalActors(10, 2, 5, 16.00, 80.00, 2);
        List<String> riderIds = new ArrayList<>();
        List<String> riderTokens = new ArrayList<>();
        for (JsonNode r : actors.get("riders")) {
            riderIds.add(r.get("id").asText());
            riderTokens.add(r.get("token").asText());
        }
        String restId = actors.get("restaurants").get(0).get("id").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        String custToken = actors.get("customers").get(0).get("token").asText();

        List<String> orderIds = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            JsonNode o = createOrder(custToken, restId, "par-" + i + "-" + UUID.randomUUID(),
                    16.01 + (i * 0.001), 80.01 + (i * 0.001));
            String oid = o.get("id").asText();
            orderIds.add(oid);
            payOrder(oid, 500.0, "evt_par_" + i + "_" + UUID.randomUUID());
            updateStatus(restToken, oid, "ACCEPTED");
            updateStatus(restToken, oid, "READY");
        }

        // Wait briefly for async dispatch workers to assign offers and riders accept them
        long deadline = System.currentTimeMillis() + 8000;
        int assigned = 0;
        while (System.currentTimeMillis() < deadline && assigned < orderIds.size()) {
            for (int i = 0; i < riderIds.size(); i++) {
                MvcResult res = mockMvc.perform(get("/api/riders/" + riderIds.get(i) + "/offers")
                                .header("Authorization", "Bearer " + riderTokens.get(i)))
                        .andReturn();
                JsonNode offers = objectMapper.readTree(res.getResponse().getContentAsString()).get("offers");
                for (JsonNode off : offers) {
                    int code = mockMvc.perform(post("/api/riders/" + riderIds.get(i) + "/offers/" + off.get("offer_id").asText() + "/accept")
                                    .header("Authorization", "Bearer " + riderTokens.get(i)))
                            .andReturn().getResponse().getStatus();
                    if (code == 200) assigned++;
                }
            }
            Thread.sleep(100);
        }

        assertThat(assigned).isEqualTo(orderIds.size());

        // Verify invariants across ALL orders & riders
        Map<String, Integer> riderLoad = new HashMap<>();
        for (String oid : orderIds) {
            OrderEntity o = orderRepository.findById(oid).orElseThrow();
            assertThat(o.getRiderId()).isNotNull();
            assertThat(o.getStatus()).isEqualTo(OrderStatus.READY);
            riderLoad.merge(o.getRiderId(), 1, Integer::sum);
        }
        for (var entry : riderLoad.entrySet()) {
            RiderEntity r = riderRepository.findById(entry.getKey()).orElseThrow();
            assertThat(entry.getValue()).isLessThanOrEqualTo(r.getCapacity());
            assertThat(r.getActiveOrderCount()).isEqualTo(entry.getValue());
        }
    }
}
