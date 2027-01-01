package com.querypilot.query.job;

import com.querypilot.constant.ApplicationConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * RabbitMQ dispatcher: publishes a {@link QueryCommand} to the
 * {@code query.process} queue. Active only when
 * {@code querypilot.messaging.enabled=true}.
 *
 * <p>A publish failure is not propagated to the request thread — the job is
 * marked {@code FAILED} so {@code POST /api/v1/queries} still returns 202 and
 * the client learns the outcome by polling.
 */
@Component
@ConditionalOnProperty(prefix = "querypilot.messaging", name = "enabled", havingValue = "true")
public class RabbitQueryJobDispatcher implements QueryJobDispatcher {

    private static final Logger log = LoggerFactory.getLogger(RabbitQueryJobDispatcher.class);

    private final RabbitTemplate rabbitTemplate;
    private final QueryJobProcessor processor;

    public RabbitQueryJobDispatcher(RabbitTemplate rabbitTemplate, QueryJobProcessor processor) {
        this.rabbitTemplate = rabbitTemplate;
        this.processor = processor;
    }

    @Override
    public void dispatch(UUID jobId, String question) {
        try {
            rabbitTemplate.convertAndSend(QueryJobMessagingConfig.QUEUE,
                    new QueryCommand(jobId, question),
                    message -> {
                        message.getMessageProperties().setCorrelationId(jobId.toString());
                        return message;
                    });
            log.debug("Published query job {} to {}", jobId, QueryJobMessagingConfig.QUEUE);
        } catch (AmqpException ex) {
            log.error("Failed to publish query job {} to RabbitMQ; marking FAILED", jobId, ex);
            processor.failQuietly(jobId, ApplicationConstants.QUERY_JOB_BUSY_MESSAGE);
        }
    }
}
