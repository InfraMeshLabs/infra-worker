package koboolean.example.controller;

import com.inframesh.node.dto.ChatResponse;
import com.inframesh.node.dto.ChatStreamResponse;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.connection.ResponseFormatGuard;
import com.inframesh.node.monitor.ActiveRequestCounter;
import com.inframesh.node.properties.NodeProperties;
import koboolean.example.service.WorkerService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * DIRECT transport entry point. DIRECT requests never pass through infra-node's OUTBOUND
 * lifecycle, so this is where they are counted in {@link ActiveRequestCounter} - from subscription
 * until the response terminates (complete, error or cancel / client disconnect). OUTBOUND requests
 * are counted by the SDK, which is why {@code WorkerService} itself never counts.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1")
public class WorkerController {

    private final WorkerService workerService;
    private final ActiveRequestCounter activeRequestCounter;
    private final NodeProperties nodeProperties;

    @PostMapping("/invoke")
    public Mono<ChatResponse> invoke(@RequestBody WorkerRequest request) {
        // DIRECT: the SDK does not own these endpoints, so refuse an undeclared / invalid responseFormat here, before the runtime is called
        // (OUTBOUND handlers are wrapped by the SDK).
        return Mono.defer(() -> {
                    ResponseFormatGuard.check(request, nodeProperties.capabilities());
                    return workerService.invoke(request);
                })
                .doOnSubscribe(subscription -> activeRequestCounter.increment())
                .doFinally(signal -> activeRequestCounter.decrement());
    }

    @PostMapping("/stream")
    public Flux<ChatStreamResponse> stream(@RequestBody WorkerRequest request) {
        return Flux.defer(() -> {
                    ResponseFormatGuard.check(request, nodeProperties.capabilities());
                    return workerService.stream(request);
                })
                .doOnSubscribe(subscription -> activeRequestCounter.increment())
                .doFinally(signal -> activeRequestCounter.decrement());
    }

}
