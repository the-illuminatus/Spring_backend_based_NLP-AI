package com.querypilot.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.querypilot.dto.response.QueryExecutionResponse;
import com.querypilot.service.QueryService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Regression guard: the V1 synchronous endpoint {@code POST /api/v1/query/generate}
 * is unchanged by Phase 2 — same route, same synchronous delegation to the
 * existing {@link QueryService}, same {@code ApiResponse<QueryExecutionResponse>}
 * contract. It is never routed through {@code QueryJob}.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class V1QueryEndpointRegressionTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private QueryService queryService;

    @Test
    @WithMockUser(username = "alice@querypilot.test")
    void synchronous_generate_still_returns_the_v1_contract() throws Exception {
        when(queryService.executeQuery(any())).thenReturn(QueryExecutionResponse.builder()
                .sql("SELECT * FROM customers")
                .executionTimeMs(7)
                .rowCount(2)
                .columns(List.of("id", "name"))
                .rows(List.of(Map.of("id", 1, "name", "A"), Map.of("id", 2, "name", "B")))
                .build());

        mockMvc.perform(post("/api/v1/query/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("question", "show me all customers"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.sql").value("SELECT * FROM customers"))
                .andExpect(jsonPath("$.data.rowCount").value(2))
                .andExpect(jsonPath("$.data.columns.length()").value(2))
                .andExpect(jsonPath("$.data.rows.length()").value(2));

        verify(queryService).executeQuery(any());
    }

    @Test
    void synchronous_generate_still_requires_authentication() throws Exception {
        mockMvc.perform(post("/api/v1/query/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("question", "x"))))
                .andExpect(status().isUnauthorized());
    }
}
