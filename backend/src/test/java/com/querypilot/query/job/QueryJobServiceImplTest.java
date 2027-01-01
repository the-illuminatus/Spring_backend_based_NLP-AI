package com.querypilot.query.job;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.when;

/**
 * {@code submit} persists a PENDING job for the current user, then — in order —
 * emits {@code QUERY_REQUESTED} and hands off to the dispatcher.
 */
@ExtendWith(MockitoExtension.class)
class QueryJobServiceImplTest {

    @Mock
    private QueryJobRepository repository;

    @Mock
    private QueryJobDispatcher dispatcher;

    @Mock
    private QueryEventEmitter eventEmitter;

    @InjectMocks
    private QueryJobServiceImpl service;

    @BeforeEach
    void authenticate() {
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(
                new UsernamePasswordAuthenticationToken("alice@querypilot.test", "n/a", List.of()));
        SecurityContextHolder.setContext(context);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void submit_persists_pending_then_emits_requested_then_dispatches() {
        when(repository.save(any(QueryJob.class))).thenAnswer(invocation -> invocation.getArgument(0));

        var accepted = service.submit("count the customers");

        assertThat(accepted.getStatus()).isEqualTo(QueryJobStatus.PENDING);
        assertThat(accepted.getStatusUrl()).isEqualTo("/api/v1/queries/" + accepted.getJobId());

        InOrder order = inOrder(repository, eventEmitter, dispatcher);
        order.verify(repository).save(argThat(job ->
                job.getUserEmail().equals("alice@querypilot.test")
                        && job.getStatus() == QueryJobStatus.PENDING));
        order.verify(eventEmitter).emit(argThat(event ->
                event.eventType() == QueryEventType.QUERY_REQUESTED
                        && event.jobId().equals(accepted.getJobId())));
        order.verify(dispatcher).dispatch(eq(accepted.getJobId()), eq("count the customers"));
    }
}
