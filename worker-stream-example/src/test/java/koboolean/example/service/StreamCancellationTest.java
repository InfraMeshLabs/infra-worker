package koboolean.example.service;

import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.ChatStreamResponse;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import reactor.core.Disposable;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The real Spring AI {@code OpenAiChatModel} stream against a local endpoint that keeps sending chunks: cancelling the stream after
 * chunks flow must close the runtime HTTP connection (the endpoint's next write fails), not only stop reading it. Before the fix the
 * connection stayed open until the call timeout (60s) while the runtime kept generating.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {"INFRAMESH_CONNECTION_MODE=DIRECT", "spring.ai.openai.api-key=test"})
class StreamCancellationTest {

    private static final String CHUNK = "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,"
            + "\"delta\":{\"role\":\"assistant\",\"content\":\"x\"},\"finish_reason\":null}]}\n\n";
    private static final Queue<CountDownLatch> CLOSED = new ConcurrentLinkedQueue<>();
    private static final Queue<String> TAG_HEADERS = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger SILENT_CALLS = new AtomicInteger();
    private static final HttpServer SERVER = start();

    @Autowired
    private WorkerService workerService;
    @Autowired
    private CancellableOpenAiCalls calls;

    private static HttpServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String tag = exchange.getRequestHeaders().getFirst(CancellableOpenAiCalls.STREAM_HEADER);
                TAG_HEADERS.add(tag == null ? "absent" : tag);
                // "endless": a chunk every 50ms until the client goes away; "short": 3 chunks then [DONE].
                boolean endless = body.contains("endless");
                if (body.contains("silent")) {
                    // A runtime still working on the first token: no response headers yet.
                    SILENT_CALLS.incrementAndGet();
                    try {
                        Thread.sleep(3_000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                CountDownLatch closed = new CountDownLatch(1);
                if (endless) {
                    CLOSED.add(closed);
                }
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    for (int i = 0; endless || i < 3; i++) {
                        out.write(CHUNK.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        Thread.sleep(50);
                    }
                    out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                } catch (IOException | InterruptedException e) {
                    closed.countDown();
                }
            });
            server.setExecutor(Executors.newCachedThreadPool());
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void openAiBaseUrl(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", () -> "http://127.0.0.1:" + SERVER.getAddress().getPort() + "/v1");
    }

    @AfterAll
    static void stop() {
        SERVER.stop(0);
    }

    @Test
    void cancelWhileChunksFlow_closesTheRuntimeConnection() throws Exception {
        CLOSED.clear();
        CountDownLatch received = new CountDownLatch(3);
        Disposable stream = workerService.stream(request("endless")).subscribe(chunk -> received.countDown());
        assertThat(received.await(5, TimeUnit.SECONDS)).as("chunks are flowing").isTrue();

        stream.dispose();

        CountDownLatch closed = CLOSED.peek();
        assertThat(closed).isNotNull();
        assertThat(closed.await(2, TimeUnit.SECONDS)).as("the runtime sees the connection closed, not only an idle reader").isTrue();
        assertThat(calls.trackedStreams()).isZero();
    }

    // The OpenAI client retries a call that failed with an IOException - a cancelled call included (after about 0.5s). The retry of an
    // ended stream must not reach the runtime: nobody reads it and nothing would cancel it.
    @Test
    void cancelBeforeTheFirstResponse_isNotRetriedAgainstTheRuntime() throws Exception {
        SILENT_CALLS.set(0);
        Disposable stream = workerService.stream(request("silent")).subscribe(chunk -> { }, error -> { });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (SILENT_CALLS.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(SILENT_CALLS).hasValue(1);

        stream.dispose();

        Thread.sleep(2_500); // past the client's retry delays (0.5s, 1s)
        assertThat(SILENT_CALLS).as("runtime calls").hasValue(1);
        assertThat(calls.trackedStreams()).isZero();
    }

    @Test
    void normalStream_completes_andTheTagHeaderIsNotSent() {
        TAG_HEADERS.clear();
        List<ChatStreamResponse> chunks = workerService.stream(request("short")).collectList().block(Duration.ofSeconds(10));

        assertThat(chunks).isNotNull();
        assertThat(chunks.stream().map(ChatStreamResponse::content).filter("x"::equals)).hasSize(3);
        assertThat(TAG_HEADERS).containsOnly("absent");
        assertThat(calls.trackedStreams()).isZero();
    }

    @Test
    void cancelRacingCompletion_isSafe_andLeavesNothingTracked() throws Exception {
        for (int i = 0; i < 20; i++) {
            CountDownLatch first = new CountDownLatch(1);
            Disposable stream = workerService.stream(request("short")).subscribe(chunk -> first.countDown(), error -> { });
            first.await(5, TimeUnit.SECONDS);
            Thread.sleep(i * 5L); // cancel at different points up to and past completion
            stream.dispose();
        }
        // doFinally runs on cancel or completion; give a just-finished stream a moment.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (calls.trackedStreams() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(calls.trackedStreams()).isZero();
        // The shared client still serves a later stream.
        assertThat(workerService.stream(request("short")).collectList().block(Duration.ofSeconds(10))).isNotEmpty();
    }

    private static WorkerRequest request(String content) {
        return new WorkerRequest(null, List.of(ChatMessage.user(content)), null, null, null, null);
    }
}
