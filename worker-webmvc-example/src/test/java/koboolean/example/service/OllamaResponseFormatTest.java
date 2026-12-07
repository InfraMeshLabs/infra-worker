package koboolean.example.service;

import com.inframesh.node.connection.NodeRequestException;
import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.ResponseFormat;
import com.inframesh.node.dto.ToolChoice;
import com.inframesh.node.dto.ToolDefinition;
import com.inframesh.node.dto.connection.NodeError;
import com.inframesh.node.dto.worker.WorkerRequest;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** WorkerRequest.responseFormat -> Ollama {@code format}, and the refusals (strict, tools together with a format). */
class OllamaResponseFormatTest {

    private static final JsonMapper JSON = JsonMapper.shared();
    private static final JsonNode SCHEMA = JSON.readTree("{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}");

    private final ChatModel chatModel = mock(ChatModel.class);
    private final WorkerService workerService = new WorkerService(chatModel);

    private static WorkerRequest request(ResponseFormat format, List<ToolDefinition> tools) {
        return new WorkerRequest(null, List.of(ChatMessage.user("Give a city")), null, tools, ToolChoice.AUTO, null, null, null, format);
    }

    private OllamaChatOptions invokeAndCapture(ResponseFormat format) {
        when(chatModel.getOptions()).thenReturn(OllamaChatOptions.builder().model("test-model").temperature(0.7).build());
        when(chatModel.call(any(Prompt.class))).thenReturn(new org.springframework.ai.chat.model.ChatResponse(List.of(new Generation(new AssistantMessage("{}")))));
        workerService.invoke(request(format, List.of()));
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(prompt.capture());
        return (OllamaChatOptions) prompt.getValue().getOptions();
    }

    @Test
    void jsonObject_becomesOllamaJsonFormat() {
        OllamaChatOptions options = invokeAndCapture(ResponseFormat.jsonObject());

        assertThat(options.getFormat()).isEqualTo("json");
        assertThat(options.getModel()).isEqualTo("test-model");
        assertThat(options.getTemperature()).as("configured default kept").isEqualTo(0.7);
        // Ollama ignored the format with thinking on (measured) - a format always goes with think: false.
        assertThat(options.getThinkOption().toJsonValue()).isEqualTo(false);
    }

    @Test
    void nonStrictJsonSchema_becomesTheSchemaObjectUnchanged() {
        assertThat((JsonNode) JSON.valueToTree(invokeAndCapture(ResponseFormat.jsonSchema("city", SCHEMA, false)).getFormat())).isEqualTo(SCHEMA);
    }

    @Test
    void strictOrWithTools_isRefusedBeforeTheRuntime() {
        assertThat(catchThrowableOfType(NodeRequestException.class,
                () -> workerService.invoke(request(ResponseFormat.jsonSchema("city", SCHEMA, true), List.of()))).getCode())
                .isEqualTo(NodeError.UNSUPPORTED_RESPONSE_FORMAT);
        assertThat(catchThrowableOfType(NodeRequestException.class,
                () -> workerService.invoke(request(ResponseFormat.jsonObject(), List.of(new ToolDefinition("f", "f", SCHEMA))))).getCode())
                .isEqualTo(NodeError.UNSUPPORTED_RESPONSE_FORMAT);
        verify(chatModel, never()).call(any(Prompt.class));
    }
}
