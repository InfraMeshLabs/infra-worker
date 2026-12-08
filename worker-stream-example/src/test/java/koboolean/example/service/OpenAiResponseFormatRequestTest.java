package koboolean.example.service;

import com.inframesh.node.connection.NodeRequestException;
import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.ToolCall;
import com.inframesh.node.dto.ToolChoice;
import com.inframesh.node.dto.ToolDefinition;
import com.inframesh.node.enums.ChatRole;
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
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * The real Spring AI {@code OpenAiChatModel} against a local HTTP endpoint: what goes out as {@code response_format} for each
 * InfraMesh {@code responseFormat}, in invoke and stream.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {"INFRAMESH_CONNECTION_MODE=DIRECT", "spring.ai.openai.api-key=test"})
class OpenAiResponseFormatRequestTest {

    private static final JsonMapper JSON = JsonMapper.shared();
    private static final List<JsonNode> REQUESTS = new CopyOnWriteArrayList<>();
    private static final List<String> RAW = new CopyOnWriteArrayList<>();
    private static final HttpServer SERVER = start();

    private static HttpServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                RAW.add(raw);
                JsonNode body = JSON.readTree(raw);
                REQUESTS.add(body);
                boolean stream = body.path("stream").asBoolean(false);
                String completion = "{\"id\":\"c\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,"
                        + "\"message\":{\"role\":\"assistant\",\"content\":\"{}\"},\"finish_reason\":\"stop\"}],"
                        + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}";
                String chunk = "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,"
                        + "\"delta\":{\"role\":\"assistant\",\"content\":\"{}\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
                byte[] bytes = (stream ? chunk : completion).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", stream ? "text/event-stream" : "application/json");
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
    static void openAiBaseUrl(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", () -> "http://127.0.0.1:" + SERVER.getAddress().getPort() + "/v1");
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
        RAW.clear();
    }

    private static WorkerRequest request(ResponseFormat format) {
        return new WorkerRequest(null, List.of(ChatMessage.user("Give a city")), null, List.of(), null, null, null, null, format);
    }

    private JsonNode sentResponseFormat() {
        assertThat(REQUESTS).hasSize(1);
        // One response_format only (extraBody does not add a second one next to Spring AI's), and the configured defaults stay.
        assertThat(RAW.get(0).split("\"response_format\"", -1)).hasSizeLessThanOrEqualTo(2);
        assertThat(REQUESTS.get(0).path("model").asString()).isEqualTo("Qwen/Qwen3.5-0.8B");
        assertThat(REQUESTS.get(0).path("temperature").asDouble()).isEqualTo(0.7);
        return REQUESTS.get(0).get("response_format");
    }

    @Test
    void jsonSchema_isSentAsReceived_nameDescriptionAndNonStrict() {
        ResponseFormat format = new ResponseFormat(ResponseFormat.Type.JSON_SCHEMA, new ResponseFormat.JsonSchema("city_answer", "A city",
                JSON.readTree("{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\",\"enum\":[\"Seoul\"]}},\"required\":[\"city\"]}"), null));

        workerService.invoke(request(format)).block(Duration.ofSeconds(10));

        JsonNode sent = sentResponseFormat();
        assertThat(sent.path("type").asString()).isEqualTo("json_schema");
        assertThat(sent.path("json_schema").path("name").asString()).isEqualTo("city_answer");
        assertThat(sent.path("json_schema").path("description").asString()).isEqualTo("A city");
        // strict absent stays absent (Spring AI's own ResponseFormat would send true here).
        assertThat(sent.path("json_schema").has("strict")).isFalse();
        assertThat(sent.path("json_schema").get("schema")).isEqualTo(format.jsonSchema().schema());
    }

    @Test
    void strictFalse_staysFalse() {
        workerService.invoke(request(ResponseFormat.jsonSchema("s", JSON.readTree("{\"type\":\"object\"}"), false))).block(Duration.ofSeconds(10));

        JsonNode strict = sentResponseFormat().path("json_schema").path("strict");
        assertThat(strict.isBoolean()).isTrue();
        assertThat(strict.asBoolean()).isFalse();
    }

    @Test
    void strictJsonSchema_staysStrict_inStream() {
        ResponseFormat format = ResponseFormat.jsonSchema("s", JSON.readTree("{\"type\":\"object\",\"additionalProperties\":false}"), true);

        workerService.stream(request(format)).collectList().block(Duration.ofSeconds(10));

        assertThat(REQUESTS.get(0).path("stream").asBoolean()).isTrue();
        assertThat(sentResponseFormat().path("json_schema").path("strict").asBoolean()).isTrue();
    }

    @Test
    void plainOptions_keepConfiguredModelAndTemperature_overrideOnlyWhatIsSet() {
        // The OpenAI-compatible API always carries options, often all empty.
        workerService.invoke(new WorkerRequest(null, List.of(ChatMessage.user("hi")), new ChatOptions(null, null, null), List.of(), null, null,
                null, null, null)).block(Duration.ofSeconds(10));
        assertThat(sentResponseFormat()).isNull();

        REQUESTS.clear();
        RAW.clear();
        workerService.stream(new WorkerRequest(null, List.of(ChatMessage.user("hi")), new ChatOptions(null, 12, 0.5), List.of(), null, null,
                null, null, null)).collectList().block(Duration.ofSeconds(10));
        assertThat(sentResponseFormat()).isNull();
        assertThat(REQUESTS.get(0).path("max_tokens").asInt(REQUESTS.get(0).path("max_completion_tokens").asInt())).isEqualTo(12);
        assertThat(REQUESTS.get(0).path("top_p").asDouble()).isEqualTo(0.5);
    }

    @Test
    void jsonObject_and_text() {
        workerService.invoke(request(ResponseFormat.jsonObject())).block(Duration.ofSeconds(10));
        assertThat(sentResponseFormat().path("type").asString()).isEqualTo("json_object");

        REQUESTS.clear();
        workerService.invoke(request(new ResponseFormat(ResponseFormat.Type.TEXT, null))).block(Duration.ofSeconds(10));
        assertThat(sentResponseFormat()).isNull();
    }

    @Test
    void toolRequests_areRefusedBeforeTheRuntime_inInvokeAndStream() {
        ToolDefinition weather = new ToolDefinition("get_weather", null, JSON.readTree("{\"type\":\"object\"}"));
        List<ChatMessage> history = List.of(ChatMessage.user("weather?"),
                new ChatMessage(ChatRole.ASSISTANT, null, List.of(new ToolCall("call_1", "get_weather", JSON.readTree("{}"))), null),
                ChatMessage.toolResult("call_1", "{}"));
        WorkerRequest offered = new WorkerRequest(null, List.of(ChatMessage.user("weather?")), null, List.of(weather), ToolChoice.AUTO, null);
        WorkerRequest historyOnly = new WorkerRequest(null, history, null, List.of(), null, null);

        assertThat(catchThrowableOfType(NodeRequestException.class, () -> workerService.invoke(offered).block(Duration.ofSeconds(10))).getCode())
                .isEqualTo(com.inframesh.node.dto.connection.NodeError.UNSUPPORTED_TOOL_CALLING);
        assertThat(catchThrowableOfType(NodeRequestException.class, () -> workerService.stream(historyOnly).collectList().block(Duration.ofSeconds(10))).getCode())
                .isEqualTo(com.inframesh.node.dto.connection.NodeError.UNSUPPORTED_TOOL_CALLING);
        assertThat(REQUESTS).as("the runtime is never called").isEmpty();

        // tool_choice none without tool history is a plain request: served, no tools sent
        workerService.invoke(new WorkerRequest(null, List.of(ChatMessage.user("hi")), null, List.of(weather), ToolChoice.NONE, null)).block(Duration.ofSeconds(10));
        assertThat(sentResponseFormat()).isNull();
        assertThat(REQUESTS.get(0).has("tools")).isFalse();
    }
}
