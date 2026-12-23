package koboolean.example.service;

import com.inframesh.node.worker.DirectCalls;
import okhttp3.Call;
import okhttp3.Request;
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer;
import org.springframework.ai.openai.http.okhttp.SpringAiOpenAiHttpClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Lets a cancelled non-streaming invoke abort its in-flight OpenAI HTTP call.
 *
 * {@code OpenAiChatModel.call()} blocks in OkHttp's {@code Call.execute()}, which a thread interrupt does not
 * stop - after an OUTBOUND CANCEL the HTTP request (and the runtime's work behind it) would otherwise keep
 * going until the response arrives. The interceptor records the {@link Call} running on the calling thread
 * into that invoke's {@link Scope}; cancelling the Mono cancels that Call only (OkHttp closes its socket),
 * never the shared client or other requests. A Call that starts after the cancel (a retry) is cancelled at once.
 *
 * Streams need the same: {@code OpenAiChatModel.stream()} runs its Call on OkHttp's dispatcher (no calling thread to
 * mark), and once chunks flow, cancelling the Flux only closes the response stream - the reader stops but the
 * socket stays open, so the runtime keeps generating (and a single-slot Ollama stays blocked writing to it) until
 * the call timeout. A stream therefore tags its request with {@link #STREAM_HEADER}; the interceptor files the Call
 * under that tag (and strips the header), and cancelling the Flux cancels that Call.
 */
@Component
public class CancellableOpenAiCalls implements OpenAiHttpClientBuilderCustomizer {

    static final String STREAM_HEADER = "X-Worker-Stream-Call";

    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();

    private final Map<String, Scope> streams = new ConcurrentHashMap<>();

    @Override
    public void customize(SpringAiOpenAiHttpClient.Builder builder) {
        builder.interceptor(chain -> {
            Request request = chain.request();
            String tag = request.header(STREAM_HEADER);
            Scope scope = tag != null ? streams.get(tag) : CURRENT.get();
            if (scope != null) {
                scope.track(chain.call());
            } else if (tag != null) {
                // Its stream has already ended: this is the OpenAI client retrying the call we cancelled. Without a scope nothing
                // could cancel it, and the runtime would generate a full answer nobody reads.
                chain.call().cancel();
            }
            return chain.proceed(tag != null ? request.newBuilder().removeHeader(STREAM_HEADER).build() : request);
        });
    }

    /**
     * Runs a streaming OpenAI call whose request carries {@link #STREAM_HEADER} with the given tag (see {@code toPrompt});
     * cancelling the returned Flux cancels its HTTP call. The tag is forgotten when the Flux ends either way.
     */
    public <T> Flux<T> stream(Function<String, Flux<T>> streamingCall) {
        return Flux.defer(() -> {
            String tag = UUID.randomUUID().toString();
            Scope scope = new Scope();
            streams.put(tag, scope);
            // endsOnCancel: the cancel closes the HTTP call, so a cancelled DIRECT stream counts as finished (DIRECT_WORKER_CALL_STATUS).
            return DirectCalls.endsOnCancel(Flux.defer(() -> streamingCall.apply(tag))
                    .doOnCancel(scope::cancel)
                    .doFinally(signal -> streams.remove(tag)));
        });
    }

    int trackedStreams() {
        return streams.size();
    }

    /** Runs the blocking OpenAI call on boundedElastic; cancelling the returned Mono cancels its HTTP call. */
    public <T> Mono<T> call(Callable<T> blockingCall) {
        return Mono.defer(() -> {
            Scope scope = new Scope();
            // DirectCalls.blocking = fromCallable on boundedElastic, and a DIRECT call counts as running until the runtime call has
            // really returned (DIRECT_WORKER_CALL_STATUS).
            return DirectCalls.blocking(() -> {
                        CURRENT.set(scope);
                        try {
                            return blockingCall.call();
                        } finally {
                            CURRENT.remove();
                        }
                    })
                    .doOnCancel(scope::cancel);
        });
    }

    static final class Scope {

        private Call call;
        private boolean cancelled;

        synchronized void track(Call call) {
            this.call = call;
            if (cancelled) {
                call.cancel();
            }
        }

        synchronized void cancel() {
            cancelled = true;
            if (call != null) {
                call.cancel();
            }
        }
    }
}
