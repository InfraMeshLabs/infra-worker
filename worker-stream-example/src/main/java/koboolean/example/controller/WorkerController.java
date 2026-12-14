package koboolean.example.controller;

import com.inframesh.node.dto.ChatResponse;
import com.inframesh.node.dto.ChatStreamResponse;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.connection.ResponseFormatGuard;
import com.inframesh.node.connection.ToolCallingGuard;
import com.inframesh.node.controller.NodeEndpoints;
import com.inframesh.node.connection.NodeRequestException;
import com.inframesh.node.dto.connection.NodeError;
import com.inframesh.node.monitor.ActiveRequestCounter;
import com.inframesh.node.properties.NodeProperties;
import koboolean.example.service.WorkerService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * DIRECT transport entry point. DIRECT requests never pass through infra-node's OUTBOUND
 * lifecycle, so this is where they are counted in {@link ActiveRequestCounter} - from subscription
 * until the response terminates (complete, error or cancel / client disconnect). OUTBOUND requests
 * are counted by the SDK, which is why {@code WorkerService} itself never counts.
 */
@RestController
@RequiredArgsConstructor
public class WorkerController {

    private final WorkerService workerService;
    private final ActiveRequestCounter activeRequestCounter;
    private final NodeProperties nodeProperties;

    // v1 for every request, v2 (DIRECT_PROTOCOL_V2) for requests carrying a response format, v3 (DIRECT_PROTOCOL_V3) for requests that depend on
    // the declared tool contract - same handler. Every path checks the response format first, then tool use (ToolCallingGuard), before any work:
    // a path that does not exist answers 404 / 405, so these checks must not depend on the path.
    @PostMapping({NodeEndpoints.INVOKE, NodeEndpoints.INVOKE_V2, NodeEndpoints.INVOKE_V3})
    public Mono<ChatResponse> invoke(@RequestBody WorkerRequest request) {
        // DIRECT: the SDK does not own these endpoints, so refuse an undeclared / invalid responseFormat or tool use here, before the runtime is called
        // (OUTBOUND handlers are wrapped by the SDK).
        return Mono.defer(() -> {
                    ResponseFormatGuard.check(request, nodeProperties.capabilities());
                    ToolCallingGuard.check(request, nodeProperties.capabilities());
                    return workerService.invoke(request);
                })
                .transform(response -> withinDeadline(request.timeoutMillis(), response))
                .doOnSubscribe(subscription -> activeRequestCounter.increment())
                .doFinally(signal -> activeRequestCounter.decrement());
    }

    @PostMapping({NodeEndpoints.STREAM, NodeEndpoints.STREAM_V2, NodeEndpoints.STREAM_V3})
    public Flux<ChatStreamResponse> stream(@RequestBody WorkerRequest request) {
        return Flux.defer(() -> {
                    ResponseFormatGuard.check(request, nodeProperties.capabilities());
                    ToolCallingGuard.check(request, nodeProperties.capabilities());
                    return workerService.stream(request);
                })
                .doOnSubscribe(subscription -> activeRequestCounter.increment())
                .doFinally(signal -> activeRequestCounter.decrement());
    }

    // Request deadline (infra-node 0.1.15 timeoutMillis), DIRECT only - over OUTBOUND the SDK enforces it, so it is never applied twice.
    // Absent: as before. Zero or negative: already expired - 504 before the runtime is called. Positive: the budget, measured from
    // subscription, bounds the call; when it runs out the call is cancelled (which aborts its runtime HTTP call) and the answer is 504.
    // The runtime's own timeouts stay - the shorter one wins. Streams are not bounded (Console does not send it for them).
    private static Mono<ChatResponse> withinDeadline(Long timeoutMillis, Mono<ChatResponse> response) {
        if (timeoutMillis == null) {
            return response;
        }
        if (timeoutMillis <= 0) {
            return Mono.error(WorkerController::deadlineExceeded);
        }
        return response.timeout(Duration.ofMillis(timeoutMillis), Mono.error(WorkerController::deadlineExceeded));
    }

    private static ResponseStatusException deadlineExceeded() {
        return new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Request deadline (timeoutMillis) exceeded");
    }

    // A malformed DIRECT request is the caller's error (400), not a Worker failure. Every other refusal keeps its existing response.
    @ExceptionHandler(NodeRequestException.class)
    public ResponseEntity<NodeError> malformed(NodeRequestException e) {
        if (!NodeError.MALFORMED_PAYLOAD.equals(e.getCode())) {
            throw e;
        }
        return ResponseEntity.badRequest().body(e.nodeError());
    }
}
