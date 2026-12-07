package koboolean.example;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The RestClient Spring AI's OllamaApi is built from sends its JSON body with Content-Length, not chunked:
 * Ollama only notices a cancelled (closed) non-streaming request when the body has a known length.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class RestClientContentLengthTest {

    @Autowired
    private RestClient.Builder restClientBuilder;

    @Test
    void requestBody_isSentWithContentLength() throws IOException {
        AtomicReference<Headers> received = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            received.set(exchange.getRequestHeaders());
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            restClientBuilder.build().post()
                    .uri("http://127.0.0.1:" + server.getAddress().getPort() + "/api/chat")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("model", "m", "stream", false))
                    .retrieve()
                    .toBodilessEntity();
        } finally {
            server.stop(0);
        }

        assertThat(received.get().getFirst("Content-Length")).isNotBlank();
        assertThat(received.get().getFirst("Transfer-Encoding")).isNull();
    }
}
