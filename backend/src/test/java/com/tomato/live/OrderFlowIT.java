package com.tomato.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.payments.WebhookVerifier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

/** HTTP-level checks of the contract: idempotency, state machine, webhook, errors. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class OrderFlowIT {
    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;
    final HttpClient http = HttpClient.newHttpClient();

    JsonNode actors;
    String custToken, restToken, restId;

    record Res(int status, JsonNode body) {}

    Res call(String method, String path, String token, Object body, Map<String, String> headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        if (token != null) b.header("Authorization", "Bearer " + token);
        if (headers != null) headers.forEach(b::header);
        String raw = body == null ? "" : (body instanceof String s ? s : mapper.writeValueAsString(body));
        b.header("Content-Type", "application/json");
        b.method(method, body == null && method.equals("GET") ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(raw));
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        return new Res(r.statusCode(), r.body().isBlank() ? null : mapper.readTree(r.body()));
    }

    @BeforeEach
    void actors() throws Exception {
        actors = call("POST", "/api/eval/actors", null, Map.of("riders", 2, "restaurants", 1, "customers", 2,
                "near", Map.of("lat", 19.07, "lng", 72.87), "rider_capacity", 2), null).body();
        custToken = actors.get("customers").get(0).get("token").asText();
        restToken = actors.get("restaurants").get(0).get("token").asText();
        restId = actors.get("restaurants").get(0).get("id").asText();
    }

    Map<String, Object> orderBody() {
        return Map.of("restaurant_id", restId, "items", List.of(Map.of("name", "Dosa", "quantity", 2, "unit_price", 90)));
    }

    @Test
    void evalActorsShape() {
        assertThat(actors.get("riders").get(0).has("id")).isTrue();
        assertThat(actors.get("riders").get(0).has("token")).isTrue();
        assertThat(actors.get("riders").get(0).get("capacity").asInt()).isEqualTo(2);
        assertThat(actors.get("restaurants").get(0).has("token")).isTrue();
        assertThat(actors.get("customers")).hasSize(2);
    }

    @Test
    void concurrentCreatesWithSameKeyMakeOneOrder() throws Exception {
        String key = UUID.randomUUID().toString();
        ExecutorService pool = Executors.newFixedThreadPool(20);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Res>> fs = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            fs.add(pool.submit(() -> { go.await(); return call("POST", "/api/orders", custToken, orderBody(), Map.of("Idempotency-Key", key)); }));
        }
        go.countDown();
        Set<String> ids = new HashSet<>();
        for (Future<Res> f : fs) {
            Res r = f.get();
            assertThat(r.status()).isEqualTo(201);
            ids.add(r.body().get("id").asText());
        }
        pool.shutdown();
        assertThat(ids).hasSize(1);
        Res same = call("POST", "/api/orders", custToken, orderBody(), Map.of("Idempotency-Key", key));
        assertThat(same.body().get("id").asText()).isEqualTo(ids.iterator().next());
        Res different = call("POST", "/api/orders", custToken, Map.of("restaurant_id", restId,
                "items", List.of(Map.of("name", "X", "quantity", 1, "unit_price", 1))), Map.of("Idempotency-Key", key));
        assertThat(different.status()).isEqualTo(422);
        assertThat(different.body().at("/error/code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void stateMachineAndPaymentGate() throws Exception {
        Res created = call("POST", "/api/orders", custToken, orderBody(), Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        String id = created.body().get("id").asText();
        assertThat(created.body().get("status").asText()).isEqualTo("PLACED");
        assertThat(created.body().get("total").decimalValue()).isEqualByComparingTo("180");

        Res illegal = call("POST", "/api/orders/" + id + "/status", restToken, Map.of("status", "PICKED_UP"), null);
        assertThat(illegal.status()).isEqualTo(409);
        assertThat(illegal.body().at("/error/code").asText()).isEqualTo("ILLEGAL_TRANSITION");

        Res unpaid = call("POST", "/api/orders/" + id + "/status", restToken, Map.of("status", "ACCEPTED"), null);
        assertThat(unpaid.status()).isEqualTo(409);
        assertThat(unpaid.body().at("/error/code").asText()).isEqualTo("PAYMENT_PENDING");

        String body = mapper.writeValueAsString(Map.of("id", "evt_" + UUID.randomUUID(), "type", "payment.succeeded",
                "data", Map.of("order_id", id, "amount", 180)));
        long t = System.currentTimeMillis() / 1000;
        Res forged = call("POST", "/api/payments/webhook", null, body, Map.of("X-Signature", WebhookVerifier.sign("nope", t, body)));
        assertThat(forged.status()).isEqualTo(401);
        Res stale = call("POST", "/api/payments/webhook", null, body, Map.of("X-Signature", WebhookVerifier.sign("whsec_aiopen_r2_test", t - 900, body)));
        assertThat(stale.status()).isEqualTo(401);
        Res good = call("POST", "/api/payments/webhook", null, body, Map.of("X-Signature", WebhookVerifier.sign("whsec_aiopen_r2_test", t, body)));
        assertThat(good.status()).isEqualTo(200);
        Res replay = call("POST", "/api/payments/webhook", null, body, Map.of("X-Signature", WebhookVerifier.sign("whsec_aiopen_r2_test", t, body)));
        assertThat(replay.body().get("duplicate").asBoolean()).isTrue();

        Res after = call("GET", "/api/orders/" + id, custToken, null, null);
        assertThat(after.body().get("payment_status").asText()).isEqualTo("PAID");
        assertThat(after.body().get("status").asText()).isEqualTo("ACCEPTED");

        Res custReady = call("POST", "/api/orders/" + id + "/status", custToken, Map.of("status", "READY"), null);
        assertThat(custReady.status()).isEqualTo(403);
        Res ready = call("POST", "/api/orders/" + id + "/status", restToken, Map.of("status", "READY"), null);
        assertThat(ready.status()).isEqualTo(200);
        Res back = call("POST", "/api/orders/" + id + "/status", restToken, Map.of("status", "ACCEPTED"), null);
        assertThat(back.status()).isEqualTo(409);
    }

    @Test
    void errorsUseOneFormat() throws Exception {
        Res noAuth = call("GET", "/api/orders/" + UUID.randomUUID(), null, null, null);
        assertThat(noAuth.status()).isEqualTo(401);
        assertThat(noAuth.body().at("/error/code").asText()).isEqualTo("UNAUTHORIZED");
        assertThat(noAuth.body().at("/error/request_id").asText()).isNotBlank();
        Res badJson = call("POST", "/api/orders", custToken, "{not json", Map.of("Idempotency-Key", "k1"));
        assertThat(badJson.status()).isEqualTo(400);
        assertThat(badJson.body().has("error")).isTrue();
        Res badId = call("GET", "/api/orders/not-a-uuid", custToken, null, null);
        assertThat(badId.status()).isEqualTo(400);
        Res missing = call("GET", "/api/orders/" + UUID.randomUUID(), custToken, null, null);
        assertThat(missing.status()).isEqualTo(404);
        assertThat(missing.body().at("/error/code").asText()).isEqualTo("ORDER_NOT_FOUND");
    }

    @Test
    void supportNeverInventsStatus() throws Exception {
        Res created = call("POST", "/api/orders", custToken, orderBody(), Map.of("Idempotency-Key", UUID.randomUUID().toString()));
        String id = created.body().get("id").asText();
        Res ans = call("POST", "/api/support/ask", custToken, Map.of("question", "where is my order?", "order_id", id), null);
        assertThat(ans.status()).isEqualTo(200);
        assertThat(ans.body().at("/facts/status").asText()).isEqualTo("PLACED");
        assertThat(ans.body().get("answer").asText()).contains("PLACED");
        assertThat(ans.body().at("/facts/delay_reason").asText()).isEqualTo("PAYMENT_PENDING");
        String other = actors.get("customers").get(1).get("token").asText();
        Res foreign = call("POST", "/api/support/ask", other, Map.of("question", "where is my order?", "order_id", id), null);
        assertThat(foreign.status()).isEqualTo(404);
    }
}
