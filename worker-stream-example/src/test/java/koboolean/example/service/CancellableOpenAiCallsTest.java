package koboolean.example.service;

import com.sun.net.httpserver.HttpServer;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.openai.http.okhttp.SpringAiOpenAiHttpClient;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Against a delayed HTTP endpoint and the same OkHttp client Spring AI builds: cancelling one invoke's Mono
 * aborts only that HTTP call, and the shared client keeps serving other and later requests.
 */
class CancellableOpenAiCallsTest {

    private final CancellableOpenAiCalls calls = new CancellableOpenAiCalls();
    private HttpServer server;
    private OkHttpClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                if (exchange.getRequestURI().getPath().equals("/slow")) {
                    Thread.sleep(5_000);
                }
                byte[] body = exchange.getRequestURI().getPath().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            } catch (InterruptedException | IOException e) {
                exchange.close();
            }
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();

        SpringAiOpenAiHttpClient.Builder builder = SpringAiOpenAiHttpClient.builder();
        calls.customize(builder);
        client = builder.build().getOkHttpClient();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void normalCall_returnsTheResponse() {
        assertThat(calls.call(() -> get("/fast")).block(Duration.ofSeconds(5))).isEqualTo("/fast");
    }

    @Test
    void cancel_abortsOnlyThatHttpCall_andTheClientKeepsWorking() throws Exception {
        CountDownLatch slowEnded = new CountDownLatch(1);
        AtomicReference<Throwable> slowFailure = new AtomicReference<>();
        Disposable slow = calls.call(() -> {
            try {
                return get("/slow");
            } catch (Throwable e) {
                slowFailure.set(e);
                throw e;
            } finally {
                slowEnded.countDown();
            }
        }).subscribe(r -> { }, e -> { });
        // Another invoke on the same client, in flight while the first one is cancelled.
        Mono<String> other = calls.call(() -> get("/slow")).cache();
        other.subscribe(r -> { }, e -> { });

        Thread.sleep(500); // both requests are now waiting for the server
        long cancelledAt = System.nanoTime();
        slow.dispose();

        assertThat(slowEnded.await(2, TimeUnit.SECONDS)).as("cancelled HTTP call ends without waiting for the response").isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - cancelledAt)).isLessThan(Duration.ofSeconds(2));
        // OkHttp closes the call's socket: the blocked read fails ("Socket closed" / "Canceled").
        assertThat(slowFailure.get()).isInstanceOf(IOException.class);

        assertThat(other.block(Duration.ofSeconds(10))).as("the other in-flight request is not affected").isEqualTo("/slow");
        assertThat(calls.call(() -> get("/fast")).block(Duration.ofSeconds(5))).as("later requests reuse the client").isEqualTo("/fast");
    }

    @Test
    void callStartedAfterCancel_isCancelledAtOnce() {
        CancellableOpenAiCalls.Scope scope = new CancellableOpenAiCalls.Scope();
        scope.cancel();
        okhttp3.Call call = client.newCall(new Request.Builder().url(url("/fast")).build());

        scope.track(call);

        assertThat(call.isCanceled()).isTrue();
    }

    private String get(String path) throws IOException {
        try (Response response = client.newCall(new Request.Builder().url(url(path)).build()).execute()) {
            return response.body().string();
        }
    }

    private String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }
}
