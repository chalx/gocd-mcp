package io.gocd.mcp.gocd;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class HttpGoCdApiClientTest {
    private HttpServer mockGoCd;
    private HttpGoCdApiClient client;
    private final AtomicReference<RecordedRequest> lastRequest = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        mockGoCd = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockGoCd.createContext("/go/", this::handleMockGoCd);
        mockGoCd.start();
        int port = mockGoCd.getAddress().getPort();
        client = new HttpGoCdApiClient("http://127.0.0.1:" + port, 10);
    }

    @AfterEach
    void tearDown() {
        if (mockGoCd != null) {
            mockGoCd.stop(0);
        }
    }

    @Test
    void normalizesBaseUrlAndSendsExpectedVersionedHeaders() throws Exception {
        assertTrue(client.getBaseUrl().endsWith("/go"));
        assertEquals("http://host:8153/go", HttpGoCdApiClient.normalizeGoBaseUrl("http://host:8153/go/"));

        JsonElement dashboard = client.getDashboard(GoCdAuth.bearer("pat-secret"));
        assertTrue(dashboard.isJsonObject());
        RecordedRequest req = lastRequest.get();
        assertEquals("GET", req.method);
        assertEquals("/go/api/dashboard", req.uri);
        assertEquals("application/vnd.go.cd.v4+json", req.accept);
        assertEquals("bearer pat-secret", req.authorization);
    }

    @Test
    void encodesPipelineSegmentsAndAddsConfirmHeaderOnMutations() throws Exception {
        JsonObject schedBody = new JsonObject();
        schedBody.addProperty("update_materials_before_scheduling", false);
        client.schedulePipeline("my pipeline", schedBody, GoCdAuth.bearer("tok-1"));

        RecordedRequest req = lastRequest.get();
        assertEquals("POST", req.method);
        assertEquals("/go/api/pipelines/my%20pipeline/schedule", req.uri);
        assertEquals("application/vnd.go.cd.v1+json", req.accept);
        assertEquals("true", req.confirm);
        assertTrue(req.body.contains("\"update_materials_before_scheduling\":false"));

        client.rerunSelectedJobs("app", 7, "build", 2, List.of("unit", "lint"), GoCdAuth.bearer("tok-1"));
        RecordedRequest rerunReq = lastRequest.get();
        assertEquals("POST", rerunReq.method);
        assertEquals("/go/api/stages/app/7/build/2/run-selected-jobs", rerunReq.uri);
        assertEquals("application/vnd.go.cd.v3+json", rerunReq.accept);
        assertEquals("true", rerunReq.confirm);
        assertTrue(rerunReq.body.contains("\"unit\""));
    }

    @Test
    void fetchesConsoleLogsAndMapsNon2xxToGoCdApiException() throws Exception {
        String log = client.getJobConsoleLog("demo", 5, "test", 1, "unit", GoCdAuth.anonymous());
        assertTrue(log.contains("BUILD FAILED"));
        assertEquals("/go/files/demo/5/test/1/unit/cruise-output/console.log", lastRequest.get().uri);

        GoCdApiException ex = assertThrows(GoCdApiException.class,
                () -> client.getPipelineStatus("missing-pipeline", GoCdAuth.anonymous()));
        assertEquals(404, ex.getStatusCode());
        assertTrue(ex.getMessage().contains("404"));
    }

    @Test
    void rejectsPathTraversalInSegments() {
        GoCdApiException ex = assertThrows(GoCdApiException.class,
                () -> client.getPipelineStatus("../admin", GoCdAuth.anonymous()));
        assertEquals(400, ex.getStatusCode());
    }

    private void handleMockGoCd(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        lastRequest.set(new RecordedRequest(
                exchange.getRequestMethod(),
                exchange.getRequestURI().toString(),
                exchange.getRequestHeaders().getFirst("Accept"),
                exchange.getRequestHeaders().getFirst("Authorization"),
                exchange.getRequestHeaders().getFirst("X-GoCD-Confirm"),
                body
        ));

        String path = exchange.getRequestURI().getPath();
        if (path.contains("missing-pipeline")) {
            respond(exchange, 404, "application/json", "{\"message\":\"Pipeline not found\"}");
            return;
        }
        if (path.endsWith("console.log")) {
            respond(exchange, 200, "text/plain", "[go] Start job\nERROR: test failed\nBUILD FAILED\n");
            return;
        }
        respond(exchange, 200, "application/json", "{\"ok\":true,\"path\":\"" + path + "\"}");
    }

    private static void respond(HttpExchange exchange, int code, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private record RecordedRequest(String method, String uri, String accept, String authorization, String confirm, String body) {
    }
}
