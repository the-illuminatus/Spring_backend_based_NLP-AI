package com.querypilot.query.job;

import com.querypilot.constant.ApplicationConstants;
import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.UUID;

/**
 * Consumes {@link QueryCommand}s from {@code query.process} and runs them
 * through the shared {@link QueryJobProcessor} (which invokes the existing
 * {@code QueryService} pipeline). Active only when
 * {@code querypilot.messaging.enabled=true}.
 *
 * <p>Manual acknowledgement: the message is acked only after the job's terminal
 * state ({@code COMPLETED} or {@code FAILED}) has been persisted. On an
 * infrastructure failure the message is requeued once; a second failure
 * dead-letters it to {@code query.process.dlq} and the job is marked
 * {@code FAILED}.
 */
@Component
@ConditionalOnProperty(prefix = "querypilot.messaging", name = "enabled", havingValue = "true")
public class QueryJobRabbitConsumer {

    private static final Logger log = LoggerFactory.getLogger(QueryJobRabbitConsumer.class);

    private final QueryJobProcessor processor;

    public QueryJobRabbitConsumer(QueryJobProcessor processor) {
        this.processor = processor;
    }

    @RabbitListener(queues = QueryJobMessagingConfig.QUEUE, ackMode = "MANUAL")
    public void onQueryCommand(QueryCommand command,
                               Channel channel,
                               @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag,
                               @Header(name = AmqpHeaders.REDELIVERED, required = false) Boolean redelivered)
            throws IOException {

        UUID jobId = command.jobId();
        try {
            processor.process(jobId, command.question());
            channel.basicAck(deliveryTag, false);
            log.debug("Acked query job {}", jobId);
        } catch (RuntimeException ex) {
            if (Boolean.TRUE.equals(redelivered)) {
                log.error("Query job {} failed again; dead-lettering to {}",
                        jobId, QueryJobMessagingConfig.DEAD_LETTER_QUEUE, ex);
                processor.failQuietly(jobId, ApplicationConstants.QUERY_JOB_PROCESSING_FAILED_MESSAGE);
                channel.basicNack(deliveryTag, false, false);
            } else {
                log.warn("Query job {} failed; requeueing for one retry", jobId, ex);
                channel.basicNack(deliveryTag, false, true);
            }
        } finally {
            // Listener-container threads are pooled and long-lived. Job owners are
            // passed explicitly (never via the security context), so nothing should
            // be here — clear defensively so no authentication can ever survive
            // from one message to the next.
            SecurityContextHolder.clearContext();
        }
    }
}
