package koboolean.example.service;

import okhttp3.Call;
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer;
import org.springframework.ai.openai.http.okhttp.SpringAiOpenAiHttpClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.concurrent.Callable;

/**
 * Lets a cancelled non-streaming invoke abort its in-flight OpenAI HTTP call.
 *
 * {@code OpenAiChatModel.call()} blocks in OkHttp's {@code Call.execute()}, which a thread interrupt does not
 * stop - after an OUTBOUND CANCEL the HTTP request (and the runtime's work behind it) would otherwise keep
 * going until the response arrives. The interceptor records the {@link Call} running on the calling thread
 * into that invoke's {@link Scope}; cancelling the Mono cancels that Call only (OkHttp closes its socket),
 * never the shared client or other requests. A Call that starts after the cancel (a retry) is cancelled at once.
 */
@Component
public class CancellableOpenAiCalls implements OpenAiHttpClientBuilderCustomizer {

    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();

    @Override
    public void customize(SpringAiOpenAiHttpClient.Builder builder) {
        builder.interceptor(chain -> {
            Scope scope = CURRENT.get();
            if (scope != null) {
                scope.track(chain.call());
            }
            return chain.proceed(chain.request());
        });
    }

    /** Runs the blocking OpenAI call on boundedElastic; cancelling the returned Mono cancels its HTTP call. */
    public <T> Mono<T> call(Callable<T> blockingCall) {
        return Mono.defer(() -> {
            Scope scope = new Scope();
            return Mono.fromCallable(() -> {
                        CURRENT.set(scope);
                        try {
                            return blockingCall.call();
                        } finally {
                            CURRENT.remove();
                        }
                    })
                    .subscribeOn(Schedulers.boundedElastic())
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
