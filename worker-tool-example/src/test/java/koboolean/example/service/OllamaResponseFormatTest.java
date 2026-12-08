package koboolean.example.service;

import com.inframesh.node.connection.NodeRequestException;
import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.ResponseFormat;
import com.inframesh.node.dto.ToolChoice;
import com.inframesh.node.dto.ToolDefinition;
import com.inframesh.node.dto.connection.NodeError;
import com.inframesh.node.dto.worker.WorkerRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WorkerRequest.responseFormat -> Ollama {@code format} (invoke and stream), and the refusals measured against Ollama
 * (strict, tools together with a format) - refused before the runtime is called.
 */
class OllamaResponseFormatTest {

    private static final JsonMapper JSON = JsonMapper.shared();
    private static final JsonNode SCHEMA = JSON.readTree("{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}},\"required\":[\"city\"]}");
    private static final List<ToolDefinition> TOOLS = List.of(new ToolDefinition("get_weather", "weather", JSON.readTree("{\"type\":\"object\"}")));

    private final ChatModel chatModel = mock(ChatModel.class);
    private WorkerService workerService;

    @BeforeEach
    void setUp() {
        when(chatModel.getOptions()).thenReturn(OllamaChatOptions.builder().model("test-model").temperature(0.7).build());
        org.springframework.ai.chat.model.ChatResponse response = new org.springframework.ai.chat.model.ChatResponse(List.of(new Generation(new AssistantMessage("{}"))));
        when(chatModel.call(any(Prompt.class))).thenReturn(response);
        when(chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(response));
        workerService = new WorkerService(chatModel);
    }

    private static WorkerRequest request(ResponseFormat format, List<ToolDefinition> tools, ToolChoice toolChoice) {
        return new WorkerRequest(null, List.of(ChatMessage.user("Give a city")), null, tools, toolChoice, null, null, null, format);
    }

    private OllamaChatOptions sentOptions() {
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(prompt.capture());
        return (OllamaChatOptions) prompt.getValue().getOptions();
    }

    @Test
    void jsonObject_becomesOllamaJsonFormat_keepingTheConfiguredModel() {
        workerService.invoke(request(ResponseFormat.jsonObject(), List.of(), null)).block();

        assertThat(sentOptions().getFormat()).isEqualTo("json");
        assertThat(sentOptions().getModel()).isEqualTo("test-model");
        assertThat(sentOptions().getTemperature()).as("configured default kept").isEqualTo(0.7);
        // Ollama ignored the format with thinking on (measured) - a format always goes with think: false.
        assertThat(sentOptions().getThinkOption().toJsonValue()).isEqualTo(false);
    }

    @Test
    void nonStrictJsonSchema_becomesTheSchemaObjectUnchanged_inInvokeAndStream() {
        ResponseFormat format = ResponseFormat.jsonSchema("city", SCHEMA, false);

        workerService.invoke(request(format, List.of(), null)).block();
        assertThat((JsonNode) JSON.valueToTree(sentOptions().getFormat())).isEqualTo(SCHEMA);

        workerService.stream(request(format, List.of(), null)).blockLast();
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).stream(prompt.capture());
        assertThat((JsonNode) JSON.valueToTree(((OllamaChatOptions) prompt.getValue().getOptions()).getFormat())).isEqualTo(SCHEMA);
        assertThat(((OllamaChatOptions) prompt.getValue().getOptions()).getFormat()).isInstanceOf(Map.class);
    }

    @Test
    void strictJsonSchema_isRefusedBeforeTheRuntime() {
        NodeRequestException refused = catchThrowableOfType(NodeRequestException.class,
                () -> workerService.invoke(request(ResponseFormat.jsonSchema("city", SCHEMA, true), List.of(), null)).block());

        assertThat(refused.getCode()).isEqualTo(NodeError.UNSUPPORTED_RESPONSE_FORMAT);
        verify(chatModel, never()).call(any(Prompt.class));
    }

    @Test
    void toolsWithAFormat_areRefused_butToolChoiceNoneIsServed() {
        NodeRequestException refused = catchThrowableOfType(NodeRequestException.class,
                () -> workerService.stream(request(ResponseFormat.jsonObject(), TOOLS, ToolChoice.AUTO)).blockLast());
        assertThat(refused.getCode()).isEqualTo(NodeError.UNSUPPORTED_RESPONSE_FORMAT);
        verify(chatModel, never()).stream(any(Prompt.class));

        // toolChoice NONE withholds the tools (existing behaviour), so the format can apply.
        workerService.invoke(request(ResponseFormat.jsonObject(), TOOLS, ToolChoice.NONE)).block();
        assertThat(sentOptions().getFormat()).isEqualTo("json");
        assertThat(sentOptions().getToolCallbacks()).as("no tools offered").isNullOrEmpty();
    }

    @Test
    void noFormat_keepsToolCallingAsBefore() {
        workerService.invoke(request(null, TOOLS, ToolChoice.AUTO)).block();
        assertThat(sentOptions().getFormat()).isNull();
        assertThat(sentOptions().getToolCallbacks()).hasSize(1);
        assertThat(sentOptions().getThinkOption()).as("plain requests keep the model's thinking default").isNull();

        org.mockito.Mockito.clearInvocations(chatModel);
        workerService.invoke(request(new ResponseFormat(ResponseFormat.Type.TEXT, null), TOOLS, ToolChoice.AUTO)).block();
        assertThat(sentOptions().getFormat()).isNull();
    }
}
