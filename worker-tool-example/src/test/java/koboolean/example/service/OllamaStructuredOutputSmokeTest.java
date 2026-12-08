package koboolean.example.service;

import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.ChatStreamResponse;
import com.inframesh.node.dto.ResponseFormat;
import com.inframesh.node.dto.worker.WorkerRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real-runtime smoke check of the Ollama adapter (the configured spring.ai.ollama base-url / model). Runs only with
 * STRUCTURED_OUTPUT_SMOKE=true and a running Ollama; it checks that the output parses as the requested JSON, not model quality.
 */
@EnabledIfEnvironmentVariable(named = "STRUCTURED_OUTPUT_SMOKE", matches = "true")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class OllamaStructuredOutputSmokeTest {

    private static final JsonMapper JSON = JsonMapper.shared();

    @Autowired
    private WorkerService workerService;

    private static WorkerRequest request(ResponseFormat format) {
        return new WorkerRequest(null, List.of(ChatMessage.user("Name one large city.")), null, List.of(), null, null, null, null, format);
    }

    @Test
    void invoke_jsonSchema() {
        ResponseFormat format = ResponseFormat.jsonSchema("city", JSON.readTree(
                "{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"},\"country\":{\"type\":\"string\"}},\"required\":[\"city\",\"country\"]}"), false);

        JsonNode answer = JSON.readTree(workerService.invoke(request(format)).block(Duration.ofMinutes(3)).message());

        assertThat(answer.path("city").isString()).isTrue();
        assertThat(answer.path("country").isString()).isTrue();
    }

    @Test
    void stream_jsonObject() {
        String text = workerService.stream(request(ResponseFormat.jsonObject())).collectList().block(Duration.ofMinutes(3)).stream()
                .map(ChatStreamResponse::content).filter(java.util.Objects::nonNull).collect(Collectors.joining());

        assertThat(JSON.readTree(text).isObject()).isTrue();
    }
}
