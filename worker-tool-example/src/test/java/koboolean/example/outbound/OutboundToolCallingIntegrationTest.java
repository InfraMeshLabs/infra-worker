package koboolean.example.outbound;

import com.inframesh.node.connection.OutboundNodeConnection;
import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.ChatResponse;
import com.inframesh.node.dto.ToolChoice;
import com.inframesh.node.dto.ToolDefinition;
import com.inframesh.node.dto.connection.NodeEnvelope;
import com.inframesh.node.dto.connection.NodeError;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.enums.NodeMessageType;
import koboolean.example.service.WorkerService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The tool example over a real OUTBOUND socket with its own application.yml capabilities (infra-node 0.1.10): HEALTH reports
 * capabilityRevision 2 with TOOL_CALLING, a tool request reaches WorkerService (on 0.1.10 without the declaration the SDK guard would
 * refuse it), and a forced tool_choice it cannot honour is refused by the SDK before WorkerService runs.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class OutboundToolCallingIntegrationTest {

    private static final UUID NODE_ID = UUID.fromString("3f1c2a9e-8b7d-4e6f-a1b2-c3d4e5f60718");
    private static final FakeConsoleServer CONSOLE = startConsole();
    private static final List<ToolDefinition> TOOLS = List.of(new ToolDefinition("get_weather", null,
            JsonMapper.shared().readTree("{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}")));

    @Autowired
    private OutboundNodeConnection connection;

    @MockitoBean
    private WorkerService workerService;

    @DynamicPropertySource
    static void outboundProperties(DynamicPropertyRegistry registry) {
        registry.add("inframesh.node.connection-mode", () -> "OUTBOUND");
        registry.add("inframesh.node.console-url", CONSOLE::baseUrl);
        registry.add("inframesh.node.node-id", NODE_ID::toString);
        registry.add("inframesh.node.credential", () -> "worker-test-credential");
        registry.add("inframesh.node.outbound.heartbeat-interval", () -> "30s");
        registry.add("inframesh.node.outbound.health-interval", () -> "200ms");
    }

    @AfterAll
    static void stopConsole() throws IOException {
        CONSOLE.close();
    }

    @Test
    void declaredToolCallingIsServedAndForcedChoiceIsRefusedBeforeTheService() throws Exception {
        JsonNode health = awaitEnvelope(NodeMessageType.HEALTH, null);
        assertThat(connection.isConnected()).isTrue();
        assertThat(health.path("payload").path("capabilityRevision").asInt()).isEqualTo(2);
        assertThat(health.path("payload").path("capabilities").toString()).contains("\"TOOL_CALLING\"").contains("\"DIRECT_PROTOCOL_V3\"")
                .doesNotContain("TOOL_CHOICE_REQUIRED").doesNotContain("TOOL_CHOICE_NAMED");

        when(workerService.invoke(any(WorkerRequest.class))).thenReturn(Mono.just(new ChatResponse("called a tool", null)));
        CONSOLE.sendTextFrame(requestFrame("req-auto", ToolChoice.AUTO));
        JsonNode response = awaitEnvelope(NodeMessageType.RESPONSE, "req-auto");
        assertThat(response.path("payload").path("message").asString()).isEqualTo("called a tool");
        verify(workerService, times(1)).invoke(any(WorkerRequest.class));

        CONSOLE.sendTextFrame(requestFrame("req-required", ToolChoice.REQUIRED));
        assertThat(awaitEnvelope(NodeMessageType.ERROR, "req-required").path("payload").path("code").asString()).isEqualTo(NodeError.UNSUPPORTED_TOOL_CHOICE);
        CONSOLE.sendTextFrame(requestFrame("req-named", ToolChoice.tool("get_weather")));
        assertThat(awaitEnvelope(NodeMessageType.ERROR, "req-named").path("payload").path("code").asString()).isEqualTo(NodeError.UNSUPPORTED_TOOL_CHOICE);
        verify(workerService, times(1)).invoke(any(WorkerRequest.class));
        verify(workerService, never()).stream(any(WorkerRequest.class));
    }

    private static FakeConsoleServer startConsole() {
        try {
            return new FakeConsoleServer();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private String requestFrame(String requestId, ToolChoice choice) {
        WorkerRequest request = new WorkerRequest(null, List.of(ChatMessage.user("weather in Seoul?")), null, TOOLS, choice, null);
        return JsonMapper.shared().writeValueAsString(new NodeEnvelope<>(
                UUID.randomUUID().toString(), NodeMessageType.REQUEST, NODE_ID, Instant.now(), requestId, request));
    }

    private JsonNode awaitEnvelope(NodeMessageType type, String requestId) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            String frame = CONSOLE.awaitTextFrame(1);
            if (frame == null) {
                continue;
            }
            JsonNode envelope = JsonMapper.shared().readTree(frame);
            if (type.name().equals(envelope.path("type").asString()) && (requestId == null || requestId.equals(envelope.path("requestId").asString()))) {
                return envelope;
            }
        }
        throw new AssertionError("Timed out waiting for " + type + " requestId=" + requestId);
    }
}
