package com.querypilot.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.querypilot.dto.response.QueryJobAcceptedResponse;
import com.querypilot.dto.response.QueryJobResponse;
import com.querypilot.exception.ResourceNotFoundException;
import com.querypilot.query.job.QueryJobService;
import com.querypilot.query.job.QueryJobStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP contract of the async query API: authentication, status codes, and the
 * response envelope. {@link QueryJobService} is mocked.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class QueryJobControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private QueryJobService queryJobService;

    private String body(String question) throws Exception {
        return objectMapper.writeValueAsString(Map.of("question", question));
    }

    @Test
    @WithMockUser(username = "alice@querypilot.test")
    void post_creates_a_job_and_returns_202_with_the_job_id_and_location() throws Exception {
        UUID jobId = UUID.randomUUID();
        when(queryJobService.submit("count the customers")).thenReturn(QueryJobAcceptedResponse.builder()
                .jobId(jobId)
                .status(QueryJobStatus.PENDING)
                .createdAt(LocalDateTime.now())
                .statusUrl("/api/v1/queries/" + jobId)
                .build());

        mockMvc.perform(post("/api/v1/queries")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("count the customers")))
                .andExpect(status().isAccepted())
                .andExpect(header().string("Location", "/api/v1/queries/" + jobId))
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.jobId").value(jobId.toString()))
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.statusUrl").value("/api/v1/queries/" + jobId))
                .andExpect(jsonPath("$.data.sql").doesNotExist())
                .andExpect(jsonPath("$.data.result").doesNotExist());
    }

    @Test
    @WithMockUser(username = "alice@querypilot.test")
    void post_rejects_a_blank_question_before_submitting() throws Exception {
        mockMvc.perform(post("/api/v1/queries")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("   ")))
                .andExpect(status().isBadRequest());

        verify(queryJobService, never()).submit(any());
    }

    @Test
    void post_without_authentication_is_rejected() throws Exception {
        mockMvc.perform(post("/api/v1/queries")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("count the customers")))
                .andExpect(status().isUnauthorized());

        verify(queryJobService, never()).submit(any());
    }

    @Test
    @WithMockUser(username = "alice@querypilot.test")
    void get_returns_the_job_state() throws Exception {
        UUID jobId = UUID.randomUUID();
        when(queryJobService.getOwnedJob(jobId.toString())).thenReturn(QueryJobResponse.builder()
                .jobId(jobId)
                .status(QueryJobStatus.RUNNING)
                .question("count the customers")
                .createdAt(LocalDateTime.now())
                .startedAt(LocalDateTime.now())
                .build());

        mockMvc.perform(get("/api/v1/queries/{id}", jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.jobId").value(jobId.toString()))
                .andExpect(jsonPath("$.data.status").value("RUNNING"));
    }

    @Test
    void get_without_authentication_is_rejected() throws Exception {
        mockMvc.perform(get("/api/v1/queries/{id}", UUID.randomUUID()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @WithMockUser(username = "bob@querypilot.test")
    void get_for_an_unknown_or_unowned_job_is_404() throws Exception {
        when(queryJobService.getOwnedJob(any()))
                .thenThrow(new ResourceNotFoundException("The requested query job could not be found."));

        mockMvc.perform(get("/api/v1/queries/{id}", UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false));

        verify(queryJobService).getOwnedJob(any());
    }
}
