package koboolean.example.controller;

import com.inframesh.node.dto.NodeHealthResponse;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DIRECT request deadline against a real (stub) Ollama runtime: the budget aborts the runtime HTTP call, the answer is 504, the
 * request is no longer counted, and the next request on the same (only) server thread runs normally. Without timeoutMillis nothing
 * changes. Stopping a real model's computation is not covered (the stub only sees the connection close).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.tomcat.threads.max=1")
class DirectDeadlineRuntimeTest {

    private static final HttpServer RUNTIME = stubOllama();
    private static final AtomicInteger RUNTIME_CALLS = new AtomicInteger();
    private static final AtomicLong RUNTIME_CLOSED_AFTER_MILLIS = new AtomicLong(-1);

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @Value("${infra.node.api-key}")
    private String apiKey;

    @DynamicPropertySource
    static void runtime(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.ollama.base-url", () -> "http://127.0.0.1:" + RUNTIME.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        RUNTIME.stop(0);
    }

    @Test
    void budgetAbortsTheRuntimeCall_thenTheNextRequestRunsNormally() throws Exception {
        long started = System.nanoTime();
        HttpResponse<String> expired = invoke("hold", 500L);
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(expired.statusCode()).isEqualTo(504);
        assertThat(elapsedMillis).isBetween(450L, 5_000L);
        awaitRuntimeClosed();
        assertThat(RUNTIME_CLOSED_AFTER_MILLIS.get()).as("runtime HTTP call closed by the Worker near the budget").isBetween(400L, 5_000L);
        assertThat(activeRequests()).isZero();

        // Same single server thread: no interrupt left over.
        assertThat(invoke("hello", 5_000L).statusCode()).isEqualTo(200);
        assertThat(invoke("hello", null).statusCode()).isEqualTo(200);
    }

    @Test
    void expiredBudget_neverCallsTheRuntime() throws Exception {
        int before = RUNTIME_CALLS.get();
        assertThat(invoke("hello", 0L).statusCode()).isEqualTo(504);
        assertThat(invoke("hello", -5L).statusCode()).isEqualTo(504);
        assertThat(RUNTIME_CALLS.get()).isEqualTo(before);
        assertThat(activeRequests()).isZero();
    }

    @Test
    void withoutTimeoutMillis_aSlowRuntimeIsNotBounded() throws Exception {
        assertThat(invoke("sleep:800", null).statusCode()).isEqualTo(200);
    }

    private HttpResponse<String> invoke(String content, Long timeoutMillis) throws Exception {
        String budget = timeoutMillis == null ? "" : ", \"timeoutMillis\": " + timeoutMillis;
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/invoke"))
                .header("X-Infra-Api-Key", apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"messages\": [{\"role\": \"USER\", \"content\": \"" + content + "\"}]" + budget + "}"))
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private int activeRequests() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/health"))
                .header("X-Infra-Api-Key", apiKey).GET().build();
        return JsonMapper.shared().readValue(httpClient.send(request, HttpResponse.BodyHandlers.ofString()).body(), NodeHealthResponse.class)
                .runtime().activeRequests();
    }

    private static void awaitRuntimeClosed() throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (RUNTIME_CLOSED_AFTER_MILLIS.get() < 0 && System.nanoTime() < until) {
            Thread.sleep(20);
        }
    }

    // Ollama /api/chat stand-in. "hold": keeps the response open (writing JSON whitespace) until the caller closes the connection and
    // records when. "sleep:N": answers after N ms. Anything else: answers at once.
    private static HttpServer stubOllama() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
            server.createContext("/api/chat", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                RUNTIME_CALLS.incrementAndGet();
                long started = System.nanoTime();
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, 0);
                OutputStream out = exchange.getResponseBody();
                try {
                    if (body.contains("hold")) {
                        while (true) {
                            out.write(' ');
                            out.flush();
                            Thread.sleep(50);
                        }
                    }
                    java.util.regex.Matcher sleep = java.util.regex.Pattern.compile("sleep:(\\d+)").matcher(body);
                    if (sleep.find()) {
                        Thread.sleep(Long.parseLong(sleep.group(1)));
                    }
                    out.write("""
                            {"model":"gemma4:e4b","created_at":"2026-01-01T00:00:00Z","message":{"role":"assistant","content":"ok"},\
                            "done":true,"done_reason":"stop","prompt_eval_count":1,"eval_count":1}""".getBytes(StandardCharsets.UTF_8));
                    out.close();
                } catch (IOException closed) {
                    RUNTIME_CLOSED_AFTER_MILLIS.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    exchange.close();
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
