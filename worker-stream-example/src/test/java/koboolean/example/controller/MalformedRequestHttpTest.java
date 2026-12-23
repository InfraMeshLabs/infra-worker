package koboolean.example.controller;

import com.inframesh.node.controller.NodeEndpoints;
import koboolean.example.support.ConnectionDiagnostics;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real HTTP: every DIRECT inference path needs the node API key (SDK 0.1.11 fail-closed filter), and a request without usable
 * messages is refused with 400 before the runtime is called (no model runtime is needed for this test).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "infra.node.api-key=" + MalformedRequestHttpTest.API_KEY)
@ExtendWith(ConnectionDiagnostics.class)
class MalformedRequestHttpTest {

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    static final String API_KEY = "3f1c2a9e-6b7d-4e8f-9a0b-1c2d3e4f5a6b";
    private final String apiKey = API_KEY;

    private int post(String path, String key, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (key != null) {
            request.header("X-Infra-Api-Key", key);
        }
        return httpClient.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    @ParameterizedTest
    @ValueSource(strings = {NodeEndpoints.INVOKE, NodeEndpoints.INVOKE_V2, NodeEndpoints.INVOKE_V3})
    void invoke_withoutKey_isUnauthorized_andMalformedMessages_areBadRequest(String path) throws Exception {
        assertThat(post(path, null, "{\"messages\":[{\"role\":\"USER\",\"content\":\"hi\"}]}")).isEqualTo(401);
        assertThat(post(path, apiKey, "{}")).isEqualTo(400);
        assertThat(post(path, apiKey, "{\"messages\":[]}")).isEqualTo(400);
        assertThat(post(path, apiKey, "{\"messages\":[{\"content\":\"no role\"}]}")).isEqualTo(400);
    }

    @ParameterizedTest
    @ValueSource(strings = {NodeEndpoints.STREAM, NodeEndpoints.STREAM_V2, NodeEndpoints.STREAM_V3})
    void stream_withoutKey_isUnauthorized_andMalformedMessages_areBadRequest(String path) throws Exception {
        assertThat(post(path, null, "{\"messages\":[{\"role\":\"USER\",\"content\":\"hi\"}]}")).isEqualTo(401);
        assertThat(post(path, apiKey, "{}")).isEqualTo(400);
    }
}
