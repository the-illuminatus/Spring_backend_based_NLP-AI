package com.querypilot.query.job;

import com.querypilot.constant.ApplicationConstants;
import com.rabbitmq.client.Channel;
import com.querypilot.query.job.QueryJobProcessor.Outcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.AmqpException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Acknowledgement semantics of the RabbitMQ consumer: ack only after the job's
 * terminal state is persisted; one requeue on infrastructure failure; then
 * dead-letter + mark the job FAILED.
 */
@ExtendWith(MockitoExtension.class)
class QueryJobRabbitConsumerTest {

    @Mock
    private QueryJobProcessor processor;

    @Mock
    private QueryJobRecheckPublisher recheckPublisher;

    @Mock
    private Channel channel;

    @InjectMocks
    private QueryJobRabbitConsumer consumer;

    @Test
    void acks_only_after_successful_processing() throws Exception {
        UUID jobId = UUID.randomUUID();

        consumer.onQueryCommand(new QueryCommand(jobId, "q"), channel, 7L, Boolean.FALSE, null);

        verify(processor).process(jobId, "q");
        verify(channel).basicAck(7L, false);
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
    }

    @Test
    void a_first_infrastructure_failure_is_requeued_once() throws Exception {
        UUID jobId = UUID.randomUUID();
        doThrow(new IllegalStateException("database unavailable")).when(processor).process(jobId, "q");

        consumer.onQueryCommand(new QueryCommand(jobId, "q"), channel, 7L, Boolean.FALSE, null);

        verify(channel).basicNack(7L, false, true);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
        verify(processor, never()).failQuietly(any(), any());
    }

    @Test
    void a_redelivered_failure_is_dead_lettered_and_the_job_is_marked_failed() throws Exception {
        UUID jobId = UUID.randomUUID();
        doThrow(new IllegalStateException("still unavailable")).when(processor).process(jobId, "q");

        consumer.onQueryCommand(new QueryCommand(jobId, "q"), channel, 9L, Boolean.TRUE, null);

        verify(channel).basicNack(9L, false, false);
        verify(processor).failQuietly(jobId, ApplicationConstants.QUERY_JOB_PROCESSING_FAILED_MESSAGE);
    }

    @Test
    void a_missing_redelivered_header_is_treated_as_a_first_attempt() throws Exception {
        UUID jobId = UUID.randomUUID();
        doThrow(new IllegalStateException("boom")).when(processor).process(jobId, "q");

        consumer.onQueryCommand(new QueryCommand(jobId, "q"), channel, 3L, null, null);

        verify(channel).basicNack(3L, false, true);
    }

    @Test
    void no_authentication_survives_on_the_listener_thread_after_success_or_failure() throws Exception {
        UUID ok = UUID.randomUUID();
        UUID failing = UUID.randomUUID();
        doThrow(new IllegalStateException("boom")).when(processor).process(failing, "q");

        placeStaleAuthentication();
        consumer.onQueryCommand(new QueryCommand(ok, "q"), channel, 1L, Boolean.FALSE, null);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();

        placeStaleAuthentication();
        consumer.onQueryCommand(new QueryCommand(failing, "q"), channel, 2L, Boolean.FALSE, null);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    private static void placeStaleAuthentication() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("stale@querypilot.test", "n/a", List.of()));
    }

    // --- JOB-1: the job is held by another worker ---------------------------

    @Test
    void a_delivery_for_a_job_held_by_another_worker_is_parked_then_acked() throws Exception {
        for (Boolean redelivered : new Boolean[] {Boolean.FALSE, Boolean.TRUE, null}) {
            QueryCommand command = new QueryCommand(UUID.randomUUID(), "q");
            Channel ch = mock(Channel.class);
            when(processor.process(command.jobId(), "q")).thenReturn(Outcome.HELD_BY_ANOTHER_WORKER);

            consumer.onQueryCommand(command, ch, 5L, redelivered, 2);

            InOrder order = inOrder(recheckPublisher, ch);
            order.verify(recheckPublisher).park(command, 3);
            order.verify(ch).basicAck(5L, false);
            verify(ch, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
        }
        verify(processor, never()).failQuietly(any(), any());
        verify(processor, never()).failAbandoned(any(), any());
    }

    @Test
    void a_job_still_held_after_the_last_recheck_is_failed_and_dead_lettered() throws Exception {
        UUID jobId = UUID.randomUUID();
        when(processor.process(jobId, "q")).thenReturn(Outcome.HELD_BY_ANOTHER_WORKER);
        when(recheckPublisher.isExhausted(40)).thenReturn(true);
        when(processor.failAbandoned(jobId, ApplicationConstants.QUERY_JOB_PROCESSING_FAILED_MESSAGE)).thenReturn(true);

        consumer.onQueryCommand(new QueryCommand(jobId, "q"), channel, 5L, false, 40);

        verify(channel).basicNack(5L, false, false);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
        verify(recheckPublisher, never()).park(any(), anyInt());
    }

    @Test
    void a_job_finished_just_before_it_would_be_abandoned_is_acked() throws Exception {
        UUID jobId = UUID.randomUUID();
        when(processor.process(jobId, "q")).thenReturn(Outcome.HELD_BY_ANOTHER_WORKER);
        when(recheckPublisher.isExhausted(40)).thenReturn(true);
        when(processor.failAbandoned(any(), any())).thenReturn(false);

        consumer.onQueryCommand(new QueryCommand(jobId, "q"), channel, 5L, false, 40);

        verify(channel).basicAck(5L, false);
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
    }

    @Test
    void a_delivery_that_cannot_be_parked_is_never_acked() throws Exception {
        UUID jobId = UUID.randomUUID();
        when(processor.process(jobId, "q")).thenReturn(Outcome.HELD_BY_ANOTHER_WORKER);
        doThrow(new AmqpException("not confirmed")).when(recheckPublisher).park(any(), anyInt());

        consumer.onQueryCommand(new QueryCommand(jobId, "q"), channel, 5L, false, null);

        verify(channel).basicNack(5L, false, true);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
    }

    @Test
    void a_failure_after_the_claim_is_dead_lettered_without_a_pointless_retry() throws Exception {
        UUID jobId = UUID.randomUUID();
        doThrow(new ClaimedJobFailedException(jobId, new IllegalStateException("db"))).when(processor).process(jobId, "q");

        consumer.onQueryCommand(new QueryCommand(jobId, "q"), channel, 5L, false, null);

        verify(channel).basicNack(5L, false, false);
        verify(processor, never()).failQuietly(any(), any());
    }
}
