package koboolean.example.service;

import com.inframesh.node.connection.NodeRequestException;
import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.ChatOptions;
import com.inframesh.node.dto.ChatResponse;
import com.inframesh.node.dto.ToolChoice;
import com.inframesh.node.dto.ToolDefinition;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.enums.FinishReason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkerServiceTest {

    @Mock
    private ChatModel chatModel;

    private WorkerService workerService;

    private WorkerRequest requestWithTools(String sessionId) {
        JsonMapper jsonMapper = JsonMapper.shared();
        return new WorkerRequest(
                sessionId,
                List.of(ChatMessage.user("What's the weather in Seoul? Use the get_weather tool.")),
                null,
                List.of(new ToolDefinition(
                        "get_weather",
                        "Get the current weather for a given city",
                        jsonMapper.readTree("{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"}}}"))),
                ToolChoice.AUTO,
                null);
    }

    private org.springframework.ai.chat.model.ChatResponse toolCallResponse() {
        AssistantMessage.ToolCall toolCall =
                new AssistantMessage.ToolCall("call-1", "function", "get_weather", "{\"city\":\"Seoul\"}");
        AssistantMessage assistantMessage = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(toolCall))
                .build();

        Generation generation = new Generation(assistantMessage,
                ChatGenerationMetadata.builder().finishReason("tool_calls").build());

        Usage usage = org.mockito.Mockito.mock(Usage.class);
        when(usage.getPromptTokens()).thenReturn(10);
        when(usage.getCompletionTokens()).thenReturn(5);
        when(usage.getTotalTokens()).thenReturn(15);

        ChatResponseMetadata metadata = ChatResponseMetadata.builder().usage(usage).build();

        return new org.springframework.ai.chat.model.ChatResponse(List.of(generation), metadata);
    }

    @Test
    void invoke_withSessionIdAndTools_toolCallingUnaffected() {
        org.springframework.ai.chat.model.ChatResponse aiResponse = toolCallResponse();
        when(chatModel.getOptions()).thenReturn(OllamaChatOptions.builder().model("test-model").build());
        when(chatModel.call(any(Prompt.class))).thenReturn(aiResponse);

        workerService = new WorkerService(chatModel);

        ChatResponse response = workerService.invoke(requestWithTools("session-123")).block();

        assertThat(response).isNotNull();
        assertThat(response.finishReason()).isEqualTo(FinishReason.TOOL_CALLS);
        assertThat(response.toolCalls()).hasSize(1);
        assertThat(response.toolCalls().get(0).name()).isEqualTo("get_weather");
    }

    @Test
    void invoke_withoutSessionIdAndTools_toolCallingUnaffected() {
        org.springframework.ai.chat.model.ChatResponse aiResponse = toolCallResponse();
        when(chatModel.getOptions()).thenReturn(OllamaChatOptions.builder().model("test-model").build());
        when(chatModel.call(any(Prompt.class))).thenReturn(aiResponse);

        workerService = new WorkerService(chatModel);

        ChatResponse response = workerService.invoke(requestWithTools(null)).block();

        assertThat(response).isNotNull();
        assertThat(response.finishReason()).isEqualTo(FinishReason.TOOL_CALLS);
        assertThat(response.toolCalls()).hasSize(1);
    }

    @Test
    void plainOptions_keepConfiguredModelAndTemperature_overrideOnlyWhatIsSet() {
        org.springframework.ai.chat.model.ChatResponse aiResponse = toolCallResponse();
        when(chatModel.getOptions()).thenReturn(OllamaChatOptions.builder().model("test-model").temperature(0.7).build());
        when(chatModel.call(any(Prompt.class))).thenReturn(aiResponse);
        workerService = new WorkerService(chatModel);
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);

        // The OpenAI-compatible API always carries options; here only max tokens is set.
        workerService.invoke(new WorkerRequest(null, List.of(ChatMessage.user("hi")), new ChatOptions(null, 32, null), List.of(), null, null))
                .block();

        verify(chatModel).call(prompt.capture());
        OllamaChatOptions sent = (OllamaChatOptions) prompt.getValue().getOptions();
        assertThat(sent.getModel()).isEqualTo("test-model");
        assertThat(sent.getTemperature()).isEqualTo(0.7);
        assertThat(sent.getMaxTokens()).isEqualTo(32);
    }

    private WorkerRequest toolsWithChoice(ToolChoice toolChoice, List<ChatMessage> messages) {
        return new WorkerRequest(null, messages, null, requestWithTools(null).tools(), toolChoice, null);
    }

    @Test
    void requiredAndNamedToolChoice_areRefusedBeforeTheRuntime_notRunAsAuto() {
        workerService = new WorkerService(chatModel);
        List<ChatMessage> ask = List.of(ChatMessage.user("weather?"));

        for (ToolChoice forced : List.of(ToolChoice.REQUIRED, ToolChoice.tool("get_weather"))) {
            assertThat(catchThrowableOfType(NodeRequestException.class, () -> workerService.invoke(toolsWithChoice(forced, ask)).block()).getCode())
                    .isEqualTo(com.inframesh.node.dto.connection.NodeError.UNSUPPORTED_TOOL_CHOICE);
            assertThat(catchThrowableOfType(NodeRequestException.class, () -> workerService.stream(toolsWithChoice(forced, ask)).blockLast()).getCode())
                    .isEqualTo(com.inframesh.node.dto.connection.NodeError.UNSUPPORTED_TOOL_CHOICE);
        }
        verifyNoInteractions(chatModel);
    }

    @Test
    void noneWithholdsToolDefinitions_andKeepsToolHistory() {
        org.springframework.ai.chat.model.ChatResponse aiResponse = toolCallResponse();
        when(chatModel.call(any(Prompt.class))).thenReturn(aiResponse);
        workerService = new WorkerService(chatModel);
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        List<ChatMessage> history = List.of(ChatMessage.user("weather?"),
                ChatMessage.assistant(null, List.of(new com.inframesh.node.dto.ToolCall("call_1", "get_weather", JsonMapper.shared().readTree("{}")))),
                ChatMessage.toolResult("call_1", "{\"temp\":31}"));

        workerService.invoke(toolsWithChoice(ToolChoice.NONE, history)).block();

        verify(chatModel).call(prompt.capture());
        // no tool definition goes out: without tools and options the prompt keeps no options at all (the model's defaults, no tools)
        OllamaChatOptions sent = (OllamaChatOptions) prompt.getValue().getOptions();
        assertThat(sent == null || sent.getToolCallbacks().isEmpty()).isTrue();
        assertThat(prompt.getValue().getInstructions()).hasSize(3);
        assertThat(prompt.getValue().getInstructions().get(2)).isInstanceOf(org.springframework.ai.chat.messages.ToolResponseMessage.class);
    }
}
