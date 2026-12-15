package koboolean.example.service;

import com.inframesh.node.connection.NodeRequestException;
import com.inframesh.node.connection.ToolCallingGuard;
import com.inframesh.node.dto.connection.NodeError;
import com.inframesh.node.dto.ChatMessage;
import com.inframesh.node.dto.ChatOptions;
import com.inframesh.node.dto.ChatResponse;
import com.inframesh.node.dto.ChatStreamResponse;
import com.inframesh.node.dto.ResponseFormat;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.dto.Usage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class WorkerService {

    private final ChatModel chatModel;
    private final CancellableOpenAiCalls openAiCalls;

    public Mono<ChatResponse> invoke(WorkerRequest request) {
        log.debug("Handling invoke request, sessionId={}", request.sessionId());

        // Cancelling this Mono (OUTBOUND CANCEL, DIRECT client disconnect) also aborts the HTTP call.
        return openAiCalls.call(() -> chatModel.call(toPrompt(request)))
                .map(response -> {
                    Generation generation = response.getResult();
                    String content = generation != null ? generation.getOutput().getText() : null;

                    return new ChatResponse(content, toUsage(response));
                });
    }

    public Flux<ChatStreamResponse> stream(WorkerRequest request) {
        log.debug("Handling stream request, sessionId={}", request.sessionId());

        // Cancelling this Flux (client disconnect, OUTBOUND CANCEL) also aborts the HTTP call - see CancellableOpenAiCalls.
        return openAiCalls.stream(tag -> chatModel.stream(toPrompt(request, tag)))
                .mapNotNull(response -> {
                    Generation generation = response.getResult();
                    return generation != null
                            ? new ChatStreamResponse(generation.getOutput().getText())
                            : null;
                });
    }

    // This example does not run tools. Refuse, before the runtime is called, a request that offers tools (tools with tool_choice other than
    // none - WorkerRequest.offersTools()) or carries tool history (assistant tool calls / tool results): answering it as plain text would
    // silently drop them. tool_choice none without tool history is a plain request. See worker-tool-example for tool calling. Same rule
    // and code as the SDK's ToolCallingGuard (this Worker declares no TOOL_CALLING), which already refuses these on every endpoint.
    private static void refuseToolCalling(WorkerRequest request) {
        if (ToolCallingGuard.usesTools(request)) {
            throw new NodeRequestException(NodeError.UNSUPPORTED_TOOL_CALLING, "This worker does not support tool calling");
        }
    }

    private Prompt toPrompt(WorkerRequest request) {
        return toPrompt(request, null);
    }

    private Prompt toPrompt(WorkerRequest request, String streamTag) {
        // A request without messages (or with a message without a role) cannot be answered - refuse it as malformed instead of failing
        // inside the runtime call. DIRECT answers it with 400 (WorkerController), OUTBOUND with MALFORMED_PAYLOAD.
        if (request.messages() == null || request.messages().isEmpty() || request.messages().stream().anyMatch(message -> message == null || message.role() == null)) {
            throw new NodeRequestException(NodeError.MALFORMED_PAYLOAD, "messages must contain at least one message with a role");
        }
        // The response format is checked first (format + tools keeps its UNSUPPORTED_RESPONSE_FORMAT refusal), then tool requests / history.
        org.springframework.ai.chat.prompt.ChatOptions options = toChatOptions(request);
        refuseToolCalling(request);
        if (streamTag != null) {
            options = withStreamTag(options, streamTag);
        }
        List<Message> messages = request.messages().stream()
                .map(this::toMessage)
                .toList();

        return new Prompt(messages, options);
    }

    private Message toMessage(ChatMessage message) {
        return switch (message.role()) {
            case SYSTEM -> new SystemMessage(message.content());
            case USER -> new UserMessage(message.content());
            case ASSISTANT -> new AssistantMessage(message.content());
            // Unreachable: tool results are refused before (refuseToolCalling).
            case TOOL -> new AssistantMessage(message.content());
        };
    }

    // The tag travels as a request header (CancellableOpenAiCalls strips it before sending). Starts from the request's options,
    // or from the model's defaults like toChatOptions does, and keeps any configured custom headers.
    private org.springframework.ai.chat.prompt.ChatOptions withStreamTag(org.springframework.ai.chat.prompt.ChatOptions options, String tag) {
        OpenAiChatOptions base = (OpenAiChatOptions) (options != null ? options : chatModel.getOptions());
        Map<String, String> headers = new HashMap<>(base.getCustomHeaders() != null ? base.getCustomHeaders() : Map.of());
        headers.put(CancellableOpenAiCalls.STREAM_HEADER, tag);
        return base.mutate().customHeaders(headers).build();
    }

    private org.springframework.ai.chat.prompt.ChatOptions toChatOptions(WorkerRequest request) {
        ChatOptions options = request.options();
        boolean format = request.responseFormat() != null && request.responseFormat().type() != ResponseFormat.Type.TEXT;
        if (options == null && !format) {
            return null;
        }
        // OpenAiChatModel (Spring AI 2.0.1) casts Prompt options to its own type and uses them without its configured defaults:
        // start from those defaults (model, temperature, ...) and override only what the request sets.
        OpenAiChatOptions.Builder builder = ((OpenAiChatOptions) chatModel.getOptions()).mutate();
        if (options != null) {
            if (options.temperature() != null) builder.temperature(options.temperature());
            if (options.maxTokens() != null) builder.maxTokens(options.maxTokens());
            if (options.topP() != null) builder.topP(options.topP());
        }
        if (format) {
            OpenAiResponseFormat.apply(request.responseFormat(), builder);
        }
        return builder.build();
    }

    private Usage toUsage(org.springframework.ai.chat.model.ChatResponse response) {
        org.springframework.ai.chat.metadata.Usage usage = response.getMetadata().getUsage();

        return new Usage(
                toLong(usage.getPromptTokens()),
                toLong(usage.getCompletionTokens()),
                toLong(usage.getTotalTokens())
        );
    }

    private Long toLong(Integer value) {
        return value != null ? value.longValue() : null;
    }
}
