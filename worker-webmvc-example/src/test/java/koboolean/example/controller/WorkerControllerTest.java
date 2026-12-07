package koboolean.example.controller;

import com.inframesh.node.dto.ChatResponse;
import com.inframesh.node.dto.Usage;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.monitor.ActiveRequestCounter;
import koboolean.example.service.WorkerService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(WorkerController.class)
@Import(ActiveRequestCounter.class)
@org.springframework.boot.context.properties.EnableConfigurationProperties(com.inframesh.node.properties.NodeProperties.class)
class WorkerControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private WorkerService workerService;

    @Test
    void invoke_withSessionId_passesSessionIdToService() throws Exception {
        when(workerService.invoke(any(WorkerRequest.class)))
                .thenReturn(new ChatResponse("hello", new Usage(1L, 1L, 2L)));

        mockMvc.perform(post("/api/v1/invoke")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sessionId": "session-123",
                                  "messages": [{"role": "USER", "content": "hi"}]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("hello"));

        ArgumentCaptor<WorkerRequest> captor = ArgumentCaptor.forClass(WorkerRequest.class);
        verify(workerService).invoke(captor.capture());
        assertThat(captor.getValue().sessionId()).isEqualTo("session-123");
    }

    @Test
    void invoke_withoutSessionId_stillInvokesNormally() throws Exception {
        when(workerService.invoke(any(WorkerRequest.class)))
                .thenReturn(new ChatResponse("hello", new Usage(1L, 1L, 2L)));

        mockMvc.perform(post("/api/v1/invoke")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "messages": [{"role": "USER", "content": "hi"}]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("hello"));

        ArgumentCaptor<WorkerRequest> captor = ArgumentCaptor.forClass(WorkerRequest.class);
        verify(workerService).invoke(captor.capture());
        assertThat(captor.getValue().sessionId()).isNull();
    }

    @Test
    void invoke_withUndeclaredResponseFormat_isRefusedBeforeTheService() {
        // application.yml declares JSON_OBJECT / JSON_SCHEMA but never _STRICT: an undeclared format must never reach the runtime.
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> mockMvc.perform(post("/api/v1/invoke")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"messages\":[{\"role\":\"USER\",\"content\":\"hi\"}],\"responseFormat\":{\"type\":\"JSON_SCHEMA\",\"jsonSchema\":{\"name\":\"a\",\"schema\":{\"type\":\"object\"},\"strict\":true}}}")))
                .hasRootCauseInstanceOf(com.inframesh.node.connection.NodeRequestException.class);
        org.mockito.Mockito.verifyNoInteractions(workerService);
    }

    @Test
    void v2Invoke_servesDeclaredFormats_andRefusesUndeclaredOnesBeforeTheService() throws Exception {
        when(workerService.invoke(any(WorkerRequest.class))).thenReturn(new ChatResponse("{}", new Usage(1L, 1L, 2L)));

        mockMvc.perform(post("/api/v2/invoke").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"messages\":[{\"role\":\"USER\",\"content\":\"hi\"}],\"responseFormat\":{\"type\":\"JSON_OBJECT\"}}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        org.mockito.Mockito.verify(workerService).invoke(any(WorkerRequest.class));

        // Declared JSON_OBJECT but not STRUCTURED_OUTPUT_WITH_TOOLS: a format offered with tools never reaches the runtime.
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> mockMvc.perform(post("/api/v2/invoke").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"messages\":[{\"role\":\"USER\",\"content\":\"hi\"}],\"tools\":[{\"name\":\"f\",\"parameters\":{\"type\":\"object\"}}],"
                                + "\"responseFormat\":{\"type\":\"JSON_OBJECT\"}}")))
                .hasRootCauseInstanceOf(com.inframesh.node.connection.NodeRequestException.class);
        org.mockito.Mockito.verifyNoMoreInteractions(workerService);
    }

    @Test
    void toolCallingRefusal_endsAsAnError_notAPlainAnswer_andIsNotRetried() {
        // The service refuses before the runtime (WorkerService.refuseToolCalling - runtime calls are checked in OllamaChatOptionsRequestTest);
        // DIRECT keeps the existing error path (an error status on the real server - DirectActiveRequestsTest), no success body, no retry.
        when(workerService.invoke(any(WorkerRequest.class))).thenThrow(new com.inframesh.node.connection.NodeRequestException(
                koboolean.example.service.WorkerService.UNSUPPORTED_TOOL_CALLING, "This worker does not support tool calling"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> mockMvc.perform(post("/api/v1/invoke").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"messages\":[{\"role\":\"USER\",\"content\":\"hi\"}],\"tools\":[{\"name\":\"f\",\"parameters\":{\"type\":\"object\"}}]}")))
                .hasRootCauseInstanceOf(com.inframesh.node.connection.NodeRequestException.class);
        org.mockito.Mockito.verify(workerService, org.mockito.Mockito.times(1)).invoke(any(WorkerRequest.class));
    }
}
