package tech.pyrx.synapse;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tech.pyrx.synapse.errors.SynapseError;
import tech.pyrx.synapse.errors.SynapseValidationError;
import tech.pyrx.synapse.internal.JsonUtil;
import tech.pyrx.synapse.model.IdentifyParams;
import tech.pyrx.synapse.model.SendParams;
import tech.pyrx.synapse.model.SendResponse;
import tech.pyrx.synapse.model.TrackParams;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** send() idempotency key: generation, reuse across retries, no retry on 409/422. */
class SendIdempotencyTest {

    private static final Pattern UUID_V4 = Pattern.compile(
        "^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}\\z");
    private static final String OK = "{\"email_log_id\":\"el_1\",\"status\":\"queued\"}";

    private final List<HttpServer> servers = new ArrayList<>();
    /** Parsed JSON bodies of every request the mock server received, in order. */
    private final List<Map<String, Object>> bodies = new CopyOnWriteArrayList<>();
    private final List<String> paths = new CopyOnWriteArrayList<>();

    @AfterEach
    void stopServers() {
        servers.forEach(s -> s.stop(0));
    }

    /** statuses[i] is the answer to request i; the last entry repeats. 409/422 carry a server code. */
    private SynapseClient client(int maxRetries, int... statuses) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/", exchange -> {
            String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, Object> parsed = JsonUtil.deserializeObject(raw);
            bodies.add(parsed);
            paths.add(exchange.getRequestURI().getPath());
            int idx = Math.min(bodies.size() - 1, statuses.length - 1);
            int status = statuses[idx];
            respond(exchange, status, bodyFor(status));
        });
        server.start();
        servers.add(server);

        SynapseClient client = new SynapseClient(new SynapseConfig()
            .apiKey("psk_test_abc123")
            .workspaceId("ws_test_1")
            .baseUrl("http://localhost:" + server.getAddress().getPort())
            .timeoutSeconds(5)
            .maxRetries(maxRetries));
        client.sleepFn = millis -> {};
        return client;
    }

    private static String bodyFor(int status) {
        switch (status) {
            case 200: return OK;
            case 409: return "{\"detail\":\"in progress\",\"code\":\"idempotency_in_progress\"}";
            case 422: return "{\"detail\":\"key reused\",\"code\":\"idempotency_key_reused\"}";
            case 503: return "{\"detail\":\"store unavailable\",\"code\":\"idempotency_store_unavailable\"}";
            default: return "{\"detail\":\"boom\"}";
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static SendParams.Builder params() {
        return SendParams.builder()
            .templateSlug("welcome")
            .to(Map.of("email", "a@example.com"));
    }

    @Test
    void e5GeneratedKeyIsReusedOnRetryAndIsUuidV4() throws Exception {
        SynapseClient client = client(3, 503, 200);

        SendResponse result = client.send(params().build());

        assertEquals("el_1", result.getEmailLogId());
        assertEquals(2, bodies.size());
        String first = (String) bodies.get(0).get("idempotency_key");
        String second = (String) bodies.get(1).get("idempotency_key");
        assertNotNull(first);
        assertTrue(UUID_V4.matcher(first).matches(), "not a UUID v4: " + first);
        assertEquals(first, second);
        assertEquals(UUID.fromString(first).toString(), first);
    }

    @Test
    void callerKeyIsSentUnchangedOnEveryAttempt() throws Exception {
        SynapseClient client = client(3, 500, 502, 200);

        client.send(params().idempotencyKey("k1").build());

        assertEquals(3, bodies.size());
        for (Map<String, Object> body : bodies) {
            assertEquals("k1", body.get("idempotency_key"));
        }
    }

    @Test
    void separateCallsGetDifferentKeysEvenWithSameParamsInstance() throws Exception {
        SynapseClient client = client(0, 200);
        SendParams shared = params().build();

        client.send(shared);
        client.send(shared);
        client.send(params().build());

        Set<Object> keys = new HashSet<>();
        for (Map<String, Object> body : bodies) {
            keys.add(body.get("idempotency_key"));
        }
        assertEquals(3, bodies.size());
        assertEquals(3, keys.size());
        // the caller's params are never mutated
        assertNull(shared.getIdempotencyKey());
        assertFalse(shared.toMap().containsKey("idempotency_key"));
    }

    @Test
    void emptyKeyIsReplacedByGeneratedUuid() throws Exception {
        SynapseClient client = client(0, 200);
        SendParams withEmpty = params().idempotencyKey("").build();

        client.send(withEmpty);

        String key = (String) bodies.get(0).get("idempotency_key");
        assertNotNull(key);
        assertTrue(UUID_V4.matcher(key).matches(), "not a UUID v4: " + key);
        assertEquals("", withEmpty.getIdempotencyKey());
    }

    @Test
    void conflict409IsNotRetriedAndCarriesServerCode() throws Exception {
        SynapseClient client = client(3, 409);

        SynapseError err = assertThrows(SynapseError.class,
            () -> client.send(params().idempotencyKey("k1").build()));

        assertEquals(1, bodies.size());
        assertEquals(409, err.getStatus());
        assertEquals("idempotency_in_progress", err.getCode());
    }

    @Test
    void keyReused422IsNotRetriedAndCarriesServerCode() throws Exception {
        SynapseClient client = client(3, 422);

        SynapseValidationError err = assertThrows(SynapseValidationError.class,
            () -> client.send(params().idempotencyKey("k1").build()));

        assertEquals(1, bodies.size());
        assertEquals(422, err.getStatus());
        assertEquals("idempotency_key_reused", err.getCode());
    }

    @Test
    void trackAndIdentifyBodiesCarryNoGeneratedKey() throws Exception {
        SynapseClient client = client(0, 200);

        client.track(TrackParams.builder().externalId("u1").eventName("e").build());
        client.identify(IdentifyParams.builder().externalId("u1").email("a@example.com").build());

        assertEquals(2, bodies.size());
        assertEquals("/v1/events", paths.get(0));
        assertEquals("/v1/contacts", paths.get(1));
        for (Map<String, Object> body : bodies) {
            assertFalse(body.containsKey("idempotency_key"));
        }
    }
}
