package com.querypilot.query.job;

import com.querypilot.constant.ApplicationConstants;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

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
    private Channel channel;

    @InjectMocks
    private QueryJobRabbitConsumer consumer;

    @Test
    void acks_only_after_successful_processing() throws Exception {
        UUID jobId = UUID.randomUUID();

        consumer.onQueryCommand(new QueryCommand(jobId, "q"), channel, 7L, Boolean.FALSE);

        verify(processor).process(jobId, "q");
        verify(channel).basicAck(7L, false);
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
    }

    @Test
    void a_first_infrastructure_failure_is_requeued_once() throws Exception {
        UUID jobId = UUID.randomUUID();
        doThrow(new IllegalStateException("database unavailable")).when(processor).process(jobId, "q");

        consumer.onQueryCommand(new QueryCommand(jobId, "q"), channel, 7L, Boolean.FALSE);

        verify(channel).basicNack(7L, false, true);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
        verify(processor, never()).failQuietly(any(), any());
    }

    @Test
    void a_redelivered_failure_is_dead_lettered_and_the_job_is_marked_failed() throws Exception {
        UUID jobId = UUID.randomUUID();
        doThrow(new IllegalStateException("still unavailable")).when(processor).process(jobId, "q");

        consumer.onQueryCommand(new QueryCommand(jobId, "q"), channel, 9L, Boolean.TRUE);

        verify(channel).basicNack(9L, false, false);
        verify(processor).failQuietly(jobId, ApplicationConstants.QUERY_JOB_PROCESSING_FAILED_MESSAGE);
    }

    @Test
    void a_missing_redelivered_header_is_treated_as_a_first_attempt() throws Exception {
        UUID jobId = UUID.randomUUID();
        doThrow(new IllegalStateException("boom")).when(processor).process(jobId, "q");

        consumer.onQueryCommand(new QueryCommand(jobId, "q"), channel, 3L, null);

        verify(channel).basicNack(3L, false, true);
    }
}
