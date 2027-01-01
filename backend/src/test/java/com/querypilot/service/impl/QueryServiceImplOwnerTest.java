package com.querypilot.service.impl;

import com.querypilot.client.LLMClient;
import com.querypilot.dto.request.QueryRequest;
import com.querypilot.dto.response.LLMResponse;
import com.querypilot.dto.response.PromptResponse;
import com.querypilot.dto.response.QueryExecutionResponse;
import com.querypilot.entity.QueryStatus;
import com.querypilot.service.PromptService;
import com.querypilot.service.QueryExecutionService;
import com.querypilot.service.QueryHistoryService;
import com.querypilot.validator.SQLValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase 3 / M0: who owns the query-history entry.
 * <ul>
 *   <li>The V1 synchronous path ({@code executeQuery(request)}) keeps resolving
 *       the owner from the security context — unchanged behaviour.</li>
 *   <li>The asynchronous path ({@code executeQuery(request, owner)}) uses the
 *       explicit owner and never consults the security context.</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class QueryServiceImplOwnerTest {

    @Mock private PromptService promptService;
    @Mock private LLMClient llmClient;
    @Mock private SQLValidator sqlValidator;
    @Mock private QueryExecutionService queryExecutionService;
    @Mock private QueryHistoryService queryHistoryService;

    private QueryServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new QueryServiceImpl(promptService, llmClient, sqlValidator, queryExecutionService,
                queryHistoryService);
        when(promptService.buildPrompt(any())).thenReturn(PromptResponse.builder().prompt("p").build());
        when(llmClient.generate(any())).thenReturn(LLMResponse.builder().content("SELECT 1").build());
        when(queryExecutionService.execute("SELECT 1")).thenReturn(QueryExecutionResponse.builder()
                .sql("SELECT 1").executionTimeMs(5).rowCount(1).columns(List.of()).rows(List.of()).build());
    }

    @Test
    void the_synchronous_path_still_resolves_the_owner_from_the_security_context() {
        service.executeQuery(QueryRequest.builder().question("q").build());

        verify(queryHistoryService).save("q", "SELECT 1", 5L, 1, QueryStatus.SUCCESS);
        verify(queryHistoryService, never())
                .save(anyString(), anyString(), anyString(), anyLong(), anyInt(), any());
    }

    @Test
    void the_asynchronous_path_records_history_for_the_explicit_owner() {
        service.executeQuery(QueryRequest.builder().question("q").build(), "owner@querypilot.test");

        verify(queryHistoryService).save("owner@querypilot.test", "q", "SELECT 1", 5L, 1, QueryStatus.SUCCESS);
        verify(queryHistoryService, never()).save(anyString(), anyString(), anyLong(), anyInt(), any());
    }

    @Test
    void sql_is_validated_before_it_is_executed_on_both_paths() {
        service.executeQuery(QueryRequest.builder().question("q").build());
        service.executeQuery(QueryRequest.builder().question("q").build(), "owner@querypilot.test");

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(sqlValidator, queryExecutionService);
        order.verify(sqlValidator).validate("SELECT 1");
        order.verify(queryExecutionService).execute("SELECT 1");
        order.verify(sqlValidator).validate("SELECT 1");
        order.verify(queryExecutionService).execute("SELECT 1");
    }
}
