package koboolean.example;

import com.inframesh.node.connection.NodeRequestHandler;
import com.inframesh.node.connection.NodeStreamRequestHandler;
import com.inframesh.node.dto.ChatResponse;
import com.inframesh.node.dto.ChatStreamResponse;
import com.inframesh.node.dto.worker.WorkerRequest;
import koboolean.example.service.WorkerService;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.restclient.RestClientCustomizer;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
public class WorkerToolExampleApplication {

    public static void main(String[] args) {
        SpringApplication.run(WorkerToolExampleApplication.class, args);
    }

    /**
     * Worker REQUEST handler: serves REQUESTs received over the OUTBOUND persistent connection with
     * the same inference pipeline DIRECT's {@code POST /api/v1/invoke} uses. infra-node's Outbound
     * Connection SDK invokes it off the WebSocket listener thread, so blocking on the reactive
     * pipeline here is safe.
     */
    @Bean
    public NodeRequestHandler<WorkerRequest, ChatResponse> outboundRequestHandler(WorkerService workerService) {
        return NodeRequestHandler.of(WorkerRequest.class, request -> workerService.invoke(request).block());
    }

    /** STREAM_REQUEST handler: the same pipeline as DIRECT's {@code POST /api/v1/stream}. The SDK owns the stream lifecycle and the active count. */
    @Bean
    public NodeStreamRequestHandler<WorkerRequest, ChatStreamResponse> outboundStreamRequestHandler(WorkerService workerService) {
        return NodeStreamRequestHandler.of(WorkerRequest.class, workerService::stream);
    }

    /**
     * Sends Ollama request bodies with Content-Length instead of chunked. Ollama (Go net/http) notices a closed
     * client connection only after it has read the request body to its end; with chunked encoding the final
     * empty chunk arrives after the JSON and is never read, so a cancelled non-streaming /api/chat (OUTBOUND
     * CANCEL, DIRECT client disconnect) kept generating until done and held the runtime. With Content-Length,
     * closing the connection stops the generation. Only non-streaming calls use RestClient (streaming goes through
     * WebClient), and their JSON request/response bodies are read whole anyway.
     */
    @Bean
    public RestClientCustomizer bufferedRequestBodies() {
        return builder -> builder.bufferContent((uri, method) -> true);
    }
}
