package com.querypilot.query.job;

import com.querypilot.constant.ApplicationConstants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class RabbitQueryJobDispatcherTest {

    @Mock
    private RabbitTemplate rabbitTemplate;

    @Mock
    private QueryJobProcessor processor;

    @InjectMocks
    private RabbitQueryJobDispatcher dispatcher;

    @Test
    void publishes_a_query_command_to_the_query_process_queue() {
        UUID jobId = UUID.randomUUID();

        dispatcher.dispatch(jobId, "count the rows");

        ArgumentCaptor<QueryCommand> command = ArgumentCaptor.forClass(QueryCommand.class);
        verify(rabbitTemplate).convertAndSend(eq("query.process"), command.capture(), any(MessagePostProcessor.class));
        assertThat(command.getValue().jobId()).isEqualTo(jobId);
        assertThat(command.getValue().question()).isEqualTo("count the rows");
        verifyNoInteractions(processor);
    }

    @Test
    void a_publish_failure_marks_the_job_failed_instead_of_throwing() {
        UUID jobId = UUID.randomUUID();
        doThrow(new AmqpException("broker unavailable")).when(rabbitTemplate)
                .convertAndSend(anyString(), any(QueryCommand.class), any(MessagePostProcessor.class));

        assertThatCode(() -> dispatcher.dispatch(jobId, "q")).doesNotThrowAnyException();

        verify(processor).failQuietly(jobId, ApplicationConstants.QUERY_JOB_BUSY_MESSAGE);
    }
}
