package koboolean.example.controller;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A caller that disconnects while the runtime keeps failing (a killed Console): the handler cannot see it, but its retries end soon, and
 * until then the DIRECT call status says RUNNING - never FINISHED while another runtime call may still follow.
 */
@Timeout(60)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"INFRAMESH_CONNECTION_MODE=DIRECT", "infra.node.api-key=" + AbandonedCallRetryTest.KEY})
class AbandonedCallRetryTest {

    static final String KEY = "6a1f3c2e-9b8d-4e7f-a6b5-c4d3e2f1a0b9";
    static final String TOKEN = "t".repeat(43);
    private static final AtomicInteger RUNTIME_CALLS = new AtomicInteger();
    private static final HttpServer RUNTIME = failingRuntime();

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void runtime(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.ollama.base-url", () -> "http://127.0.0.1:" + RUNTIME.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        RUNTIME.stop(0);
    }

    @Test
    void retriesOfAnAbandonedCallEndSoon_andOnlyThenItIsFinished() throws Exception {
        int before = RUNTIME_CALLS.get();
        HttpClient http = HttpClient.newHttpClient();
        String callId = UUID.randomUUID().toString();
        CompletableFuture<HttpResponse<String>> call = http.sendAsync(request("/api/v1/invoke").header("X-Infra-Worker-Call-Id", callId)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"messages\":[{\"role\":\"USER\",\"content\":\"hi\"}]}")).build(), HttpResponse.BodyHandlers.ofString());
        while (RUNTIME_CALLS.get() == before) {
            Thread.sleep(10);
        }
        call.cancel(true);

        long abandonedAt = System.nanoTime();
        String status;
        while ((status = http.send(request("/api/v1/calls/" + callId).GET().build(), HttpResponse.BodyHandlers.ofString()).body()).contains("RUNNING")) {
            Thread.sleep(50);
        }
        assertThat(status).contains("FINISHED");
        assertThat(RUNTIME_CALLS.get() - before).isBetween(3, 4); // the first call and its retries, all before FINISHED
        assertThat((System.nanoTime() - abandonedAt) / 1_000_000).isBetween(1_000L, 15_000L);
        int calls = RUNTIME_CALLS.get();
        Thread.sleep(1_500);
        assertThat(RUNTIME_CALLS).hasValue(calls);
    }

    /** The deadline also ends the retries: it fires while the first back-off sleeps, and no runtime call follows. */
    @Test
    void deadlineDuringTheBackOff_endsTheRetries() throws Exception {
        int before = RUNTIME_CALLS.get();
        long started = System.nanoTime();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request("/api/v1/invoke").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"messages\":[{\"role\":\"USER\",\"content\":\"hi\"}],\"timeoutMillis\":500}")).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(504);
        assertThat((System.nanoTime() - started) / 1_000_000).isBetween(450L, 950L);
        Thread.sleep(4_000);    // both back-offs (1s + 2s) would be over
        assertThat(RUNTIME_CALLS.get() - before).isEqualTo(1);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).header("X-Infra-Api-Key", KEY).header("X-Infra-Worker-Call-Token", TOKEN);
    }

    private static HttpServer failingRuntime() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/chat", exchange -> {
                RUNTIME_CALLS.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(503, -1);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
