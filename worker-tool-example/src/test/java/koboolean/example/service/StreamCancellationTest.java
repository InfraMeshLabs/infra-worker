package koboolean.example.service;

import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.worker.WorkerRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import reactor.core.Disposable;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** A cancelled stream closes its Ollama connection at once, whether or not the first token has arrived (a raw socket plays Ollama). */
@Timeout(30)
@SpringBootTest(properties = {"INFRAMESH_CONNECTION_MODE=DIRECT", "infra.node.api-key=6a1f3c2e-9b8d-4e7f-a6b5-c4d3e2f1a0b9"})
class StreamCancellationTest {

    private static final ServerSocket RUNTIME = listen();
    private static final BlockingQueue<Socket> CALLS = new LinkedBlockingQueue<>();

    @Autowired
    private WorkerService workerService;

    @DynamicPropertySource
    static void runtime(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.ollama.base-url", () -> "http://127.0.0.1:" + RUNTIME.getLocalPort());
    }

    @AfterAll
    static void stop() throws IOException {
        RUNTIME.close();
    }

    @Test
    void beforeTheResponse() throws Exception {
        assertClosedOnCancel("");
    }

    @Test
    void afterTheResponseHeaders_beforeTheFirstToken() throws Exception {
        assertClosedOnCancel("HTTP/1.1 200 OK\r\nContent-Type: application/x-ndjson\r\nTransfer-Encoding: chunked\r\n\r\n");
    }

    @Test
    void afterTheFirstToken() throws Exception {
        String token = "{\"model\":\"m\",\"created_at\":\"2026-01-01T00:00:00Z\",\"message\":{\"role\":\"assistant\",\"content\":\"a\"},\"done\":false}\n";
        assertClosedOnCancel("HTTP/1.1 200 OK\r\nContent-Type: application/x-ndjson\r\nTransfer-Encoding: chunked\r\n\r\n"
                + Integer.toHexString(token.length()) + "\r\n" + token + "\r\n");
    }

    /** A cancelled invoke makes no further runtime call: neither when its call is cut nor while it waits to retry a failed one. */
    @ParameterizedTest
    @ValueSource(strings = {"", "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"})
    void cancelledInvoke_isNotRetried(String answered) throws Exception {
        Disposable invoke = workerService.invoke(new WorkerRequest(null, List.of(ChatMessage.user("hi")), null, null, null, null)).subscribe();
        try (Socket call = CALLS.poll(10, TimeUnit.SECONDS)) {
            assertThat(call).isNotNull();
            call.getOutputStream().write(answered.getBytes(StandardCharsets.UTF_8));
            Thread.sleep(300);
            invoke.dispose();
            assertThat(CALLS.poll(5, TimeUnit.SECONDS)).as("another runtime call").isNull();
        }
    }

    private void assertClosedOnCancel(String answeredSoFar) throws Exception {
        Disposable stream = workerService.stream(new WorkerRequest(null, List.of(ChatMessage.user("hi")), null, null, null, null)).subscribe();
        try (Socket call = CALLS.poll(10, TimeUnit.SECONDS)) {
            assertThat(call).isNotNull();
            call.getOutputStream().write(answeredSoFar.getBytes(StandardCharsets.UTF_8));
            Thread.sleep(300);
            long cancelledAt = System.nanoTime();
            stream.dispose();
            call.setSoTimeout(5_000);
            byte[] buffer = new byte[8192];
            try {
                while (call.getInputStream().read(buffer) >= 0) {
                    // the request itself
                }
            } catch (java.net.SocketTimeoutException e) {
                throw new AssertionError("the runtime connection is still open 5s after the cancel", e);
            } catch (IOException reset) {
                // closed as well
            }
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelledAt)).isLessThan(2_000);
        }
    }

    private static ServerSocket listen() {
        try {
            ServerSocket server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            Thread acceptor = new Thread(() -> {
                try {
                    while (true) {
                        CALLS.add(server.accept());
                    }
                } catch (IOException closed) {
                    // test over
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
