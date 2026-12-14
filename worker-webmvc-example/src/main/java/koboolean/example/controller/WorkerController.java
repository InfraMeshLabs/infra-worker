package koboolean.example.controller;

import com.inframesh.node.dto.ChatResponse;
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
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * DIRECT transport entry point. DIRECT requests never pass through infra-node's OUTBOUND
 * lifecycle, so this is where they are counted in {@link ActiveRequestCounter}. OUTBOUND requests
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
    public ChatResponse invoke(@RequestBody WorkerRequest request) {
        // DIRECT: the SDK does not own this endpoint, so refuse an undeclared / invalid responseFormat or tool use here, before the runtime is called
        // (the OUTBOUND handler is wrapped by the SDK).
        ResponseFormatGuard.check(request, nodeProperties.capabilities());
        ToolCallingGuard.check(request, nodeProperties.capabilities());
        activeRequestCounter.increment();
        try {
            // Request deadline (timeoutMillis): DIRECT only - the SDK enforces it over OUTBOUND (DirectRequestDeadline).
            return DirectRequestDeadline.run(request.timeoutMillis(), () -> workerService.invoke(request));
        } finally {
            activeRequestCounter.decrement();
        }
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
