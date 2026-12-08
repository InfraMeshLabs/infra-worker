package koboolean.example.service;

import com.inframesh.node.dto.ResponseFormat;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Puts {@code WorkerRequest.responseFormat} on the OpenAI-compatible request ({@code response_format}) unchanged.
 * <ul>
 *     <li>{@code JSON_OBJECT}: Spring AI's own option ({@code {"type": "json_object"}}).</li>
 *     <li>{@code JSON_SCHEMA}: sent through {@code extraBody} as the whole {@code response_format} object. Spring AI 2.0.1's
 *     {@code OpenAiChatModel.ResponseFormat} cannot carry it as requested: it always names the schema {@code "json_schema"},
 *     drops {@code description} and sends {@code strict: true} when strict is not set - a non-strict request would silently
 *     become strict. Here {@code name}, {@code description}, {@code schema} and {@code strict} (omitted when not set) go out
 *     exactly as InfraMesh received them.</li>
 * </ul>
 * Whether the runtime behind the base URL (OpenAI, vLLM, Ollama's /v1, ...) honours {@code response_format} and
 * {@code strict} is a property of that runtime - declare {@code infra.node.capabilities} only for what was checked there.
 */
final class OpenAiResponseFormat {

    private static final JsonMapper JSON = JsonMapper.shared();

    private OpenAiResponseFormat() {
    }

    static void apply(ResponseFormat format, OpenAiChatOptions.Builder options) {
        if (format == null || format.type() == ResponseFormat.Type.TEXT) {
            return;
        }
        if (format.type() == ResponseFormat.Type.JSON_OBJECT) {
            options.responseFormat(OpenAiChatModel.ResponseFormat.builder().type(OpenAiChatModel.ResponseFormat.Type.JSON_OBJECT).build());
            return;
        }
        Map<String, Object> jsonSchema = new LinkedHashMap<>();
        jsonSchema.put("name", format.jsonSchema().name());
        if (format.jsonSchema().description() != null) {
            jsonSchema.put("description", format.jsonSchema().description());
        }
        jsonSchema.put("schema", JSON.convertValue(format.jsonSchema().schema(), Map.class));
        // strict exactly as requested: omitted stays omitted (the runtime's default), false / true as given.
        if (format.jsonSchema().strict() != null) {
            jsonSchema.put("strict", format.jsonSchema().strict());
        }
        options.extraBody(Map.of("response_format", Map.of("type", "json_schema", "json_schema", jsonSchema)));
    }
}
