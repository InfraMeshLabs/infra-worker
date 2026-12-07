package koboolean.example.service;

import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.ChatOptions;
import com.inframesh.node.dto.ResponseFormat;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The real Spring AI {@code OllamaChatModel} against a local /api/chat endpoint: the configured model and temperature
 * (application.yml) stay on every request, and only what the request sets is overridden. Spring AI 2.0.1 does not merge
 * Prompt options with the model's defaults, so options without a model used to fail with "model cannot be null or empty".
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = "INFRAMESH_CONNECTION_MODE=DIRECT")
class OllamaChatOptionsRequestTest {

    private static final JsonMapper JSON = JsonMapper.shared();
    private static final List<JsonNode> REQUESTS = new CopyOnWriteArrayList<>();
    private static final HttpServer SERVER = start();

    private static HttpServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/chat", exchange -> {
                REQUESTS.add(JSON.readTree(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                byte[] bytes = ("{\"model\":\"m\",\"created_at\":\"2026-01-01T00:00:00Z\",\"message\":{\"role\":\"assistant\",\"content\":\"hi\"},"
                        + "\"done\":true,\"done_reason\":\"stop\",\"prompt_eval_count\":1,\"eval_count\":1}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void ollamaBaseUrl(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.ollama.base-url", () -> "http://127.0.0.1:" + SERVER.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        SERVER.stop(0);
    }

    @Autowired
    private WorkerService workerService;

    @BeforeEach
    void clear() {
        REQUESTS.clear();
    }

    private JsonNode send(ChatOptions options, ResponseFormat format) {
        WorkerRequest request = new WorkerRequest(null, List.of(ChatMessage.user("hello")), options, List.of(), null, null, null, null, format);
        assertThat(workerService.invoke(request).message()).isEqualTo("hi");
        assertThat(REQUESTS).hasSize(1);
        JsonNode sent = REQUESTS.get(0);
        assertThat(sent.path("model").asString()).isEqualTo("gemma4:e4b");
        return sent.path("options");
    }

    @Test
    void noOptions_usesConfiguredDefaults() {
        assertThat(send(null, null).path("temperature").asDouble()).isEqualTo(0.7);
    }

    @Test
    void emptyOptions_keepConfiguredModelAndTemperature() {
        // What the OpenAI-compatible API sends for a request without temperature / max tokens / top_p.
        JsonNode options = send(new ChatOptions(null, null, null), null);
        assertThat(options.path("temperature").asDouble()).isEqualTo(0.7);
        assertThat(options.has("num_predict")).isFalse();
    }

    @Test
    void temperatureOnly_overridesTemperature() {
        assertThat(send(new ChatOptions(0.2, null, null), null).path("temperature").asDouble()).isEqualTo(0.2);
    }

    @Test
    void maxTokensOnly_keepsConfiguredTemperature() {
        JsonNode options = send(new ChatOptions(null, 32, null), null);
        assertThat(options.path("num_predict").asInt()).isEqualTo(32);
        assertThat(options.path("temperature").asDouble()).isEqualTo(0.7);
    }

    @Test
    void allOptions_overrideEach() {
        JsonNode options = send(new ChatOptions(0.1, 16, 0.5), null);
        assertThat(options.path("temperature").asDouble()).isEqualTo(0.1);
        assertThat(options.path("num_predict").asInt()).isEqualTo(16);
        assertThat(options.path("top_p").asDouble()).isEqualTo(0.5);
    }

    @Test
    void textFormat_isPlain_andJsonObjectKeepsOptions() {
        assertThat(REQUESTS).isEmpty();
        send(new ChatOptions(null, 8, null), new ResponseFormat(ResponseFormat.Type.TEXT, null));
        assertThat(REQUESTS.get(0).has("format")).isFalse();

        REQUESTS.clear();
        JsonNode options = send(new ChatOptions(null, 8, null), ResponseFormat.jsonObject());
        assertThat(REQUESTS.get(0).path("format").asString()).isEqualTo("json");
        assertThat(options.path("num_predict").asInt()).isEqualTo(8);
        assertThat(options.path("temperature").asDouble()).isEqualTo(0.7);
    }
}
