package koboolean.example.service;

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

import java.util.List;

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

        return chatModel.stream(toPrompt(request))
                .mapNotNull(response -> {
                    Generation generation = response.getResult();
                    return generation != null
                            ? new ChatStreamResponse(generation.getOutput().getText())
                            : null;
                });
    }

    private Prompt toPrompt(WorkerRequest request) {
        List<Message> messages = request.messages().stream()
                .map(this::toMessage)
                .toList();

        return new Prompt(messages, toChatOptions(request));
    }

    private Message toMessage(ChatMessage message) {
        return switch (message.role()) {
            case SYSTEM -> new SystemMessage(message.content());
            case USER -> new UserMessage(message.content());
            case ASSISTANT -> new AssistantMessage(message.content());
            // This module does not support Tool Calling; see worker-tool-example for that.
            case TOOL -> new AssistantMessage(message.content());
        };
    }

    private org.springframework.ai.chat.prompt.ChatOptions toChatOptions(WorkerRequest request) {
        ChatOptions options = request.options();
        if (request.responseFormat() != null && request.responseFormat().type() != ResponseFormat.Type.TEXT) {
            // response_format needs the OpenAI options type: start from the configured defaults (model, temperature, ...) as the
            // plain path does, and override only what the request sets.
            OpenAiChatOptions.Builder builder = ((OpenAiChatOptions) chatModel.getOptions()).mutate();
            if (options != null) {
                if (options.temperature() != null) builder.temperature(options.temperature());
                if (options.maxTokens() != null) builder.maxTokens(options.maxTokens());
                if (options.topP() != null) builder.topP(options.topP());
            }
            OpenAiResponseFormat.apply(request.responseFormat(), builder);
            return builder.build();
        }
        if (options == null) {
            return null;
        }

        return org.springframework.ai.chat.prompt.ChatOptions.builder()
                .temperature(options.temperature())
                .maxTokens(options.maxTokens())
                .topP(options.topP())
                .build();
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
