package koboolean.example.service;

import com.inframesh.node.worker.WorkerCalls;
import org.springframework.boot.webclient.WebClientCustomizer;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * Makes cancelling a stream close its Ollama HTTP call at once, also before the first token.
 *
 * Spring AI's {@code OllamaApi.streamingChat} groups chunks with {@code windowUntil}, which holds back a cancel while its first window
 * is open: until the first chunk arrives nothing upstream is cancelled, the socket stays open and Ollama goes on loading the model and
 * reading the prompt for a caller that is gone. Here the stream carries its own cancel signal in the Reactor Context and the HTTP
 * exchange ends on it, below that operator. Calls without the signal are untouched.
 */
@Component
public class CancellableOllamaStreams implements WebClientCustomizer {

    private record Cancelled(Sinks.Empty<Void> signal) {
    }

    @Override
    public void customize(WebClient.Builder builder) {
        builder.filter((request, next) -> Mono.deferContextual(context -> {
            Cancelled cancelled = context.getOrDefault(Cancelled.class, null);
            if (cancelled == null) {
                return next.exchange(request);
            }
            return next.exchange(request)
                    .map(response -> response.mutate().body(body -> body.takeUntilOther(cancelled.signal().asMono())).build())
                    .takeUntilOther(cancelled.signal().asMono());
        }));
    }

    /**
     * Cancelling the returned Flux ends the HTTP call that {@code stream} makes - which is what {@code endsOnCancel} tells
     * Console (DIRECT_WORKER_CALL_STATUS, and over OUTBOUND).
     */
    static <T> Flux<T> cancellable(Flux<T> stream) {
        return Flux.defer(() -> {
            Cancelled cancelled = new Cancelled(Sinks.empty());
            return WorkerCalls.endsOnCancel(stream.contextWrite(context -> context.put(Cancelled.class, cancelled))
                    .doOnCancel(cancelled.signal()::tryEmitEmpty));
        });
    }
}
