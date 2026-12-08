package koboolean.example.service;

import com.inframesh.node.connection.NodeRequestException;
import com.inframesh.node.dto.ResponseFormat;
import com.inframesh.node.dto.connection.NodeError;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.enums.ToolChoiceMode;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

/**
 * Maps {@code WorkerRequest.responseFormat} onto Ollama's {@code format}: {@code JSON_OBJECT} becomes {@code "json"},
 * {@code JSON_SCHEMA} the schema object itself (unchanged), always with thinking turned off ({@link #apply}). Checked against
 * Ollama 0.40.21 with gemma4:e4b and qwen3:14b, invoke and stream:
 * <ul>
 *     <li>both formats constrain the output only with {@code think: false} - with thinking left at the model default (or on), Ollama
 *     silently ignored the format and answered in plain text (gemma4) or returned no / broken JSON (qwen3);</li>
 *     <li>Ollama refuses a {@code $ref} outside the document (and does not fetch it);</li>
 *     <li>Ollama has no strict mode and builds its grammar from the schema without promising every keyword is enforced - a
 *     {@code strict} schema is refused rather than served as best effort;</li>
 *     <li>with a format set the model stops calling tools and answers the tool call as JSON content instead - a request that
 *     offers tools together with a format is refused rather than losing its tool calls.</li>
 * </ul>
 * Ollama's {@code format} has no place for the schema's {@code name} / {@code description}. Refusals are
 * {@code UNSUPPORTED_RESPONSE_FORMAT}, before the runtime is called. Declare {@code STRUCTURED_OUTPUT_JSON_OBJECT} /
 * {@code STRUCTURED_OUTPUT_JSON_SCHEMA} only for an Ollama / model checked to honour them; never {@code _STRICT}.
 */
final class OllamaResponseFormat {

    private static final JsonMapper JSON = JsonMapper.shared();

    private OllamaResponseFormat() {
    }

    /** Adds the format and turns thinking off; leaves the options untouched for no format (absent / TEXT). */
    static void apply(WorkerRequest request, OllamaChatOptions.Builder options) {
        Object format = of(request);
        if (format != null) {
            options.format(format).disableThinking();
        }
    }

    /** {@code null} for no format (absent / TEXT) - the request runs exactly as before. */
    static Object of(WorkerRequest request) {
        ResponseFormat format = request.responseFormat();
        if (format == null || format.type() == ResponseFormat.Type.TEXT) {
            return null;
        }
        if (format.jsonSchema() != null && format.jsonSchema().isStrict()) {
            throw unsupported("This worker's Ollama runtime cannot guarantee a strict JSON schema");
        }
        if (offersTools(request)) {
            throw unsupported("This worker's Ollama runtime does not call tools while a response format is set");
        }
        return format.type() == ResponseFormat.Type.JSON_OBJECT ? "json" : JSON.convertValue(format.jsonSchema().schema(), Map.class);
    }

    private static boolean offersTools(WorkerRequest request) {
        return request.tools() != null && !request.tools().isEmpty()
                && !(request.toolChoice() != null && request.toolChoice().mode() == ToolChoiceMode.NONE);
    }

    private static NodeRequestException unsupported(String message) {
        return new NodeRequestException(NodeError.UNSUPPORTED_RESPONSE_FORMAT, message);
    }
}
