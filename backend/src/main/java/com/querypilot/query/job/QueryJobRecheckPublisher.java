package com.querypilot.query.job;

import com.rabbitmq.client.AMQP;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.support.DefaultMessagePropertiesConverter;

import java.nio.charset.StandardCharsets;

/**
 * Parks a {@link QueryCommand} in {@code query.process.recheck}. When the
 * per-message TTL expires RabbitMQ moves it back to {@code query.process}, so a
 * delivery for a job another worker holds is looked at again later without
 * blocking a consumer or spinning on requeue.
 *
 * <p>The body and type header are those of any other {@code QueryCommand};
 * {@link #RECHECK_HEADER} is the only addition.
 */
public class QueryJobRecheckPublisher {

    /** How many times this delivery has been parked. Absent on a first delivery. */
    public static final String RECHECK_HEADER = "x-querypilot-recheck";

    private static final long CONFIRM_TIMEOUT_MS = 5_000;

    private final RabbitTemplate rabbitTemplate;
    private final long delayMs;
    private final int maxRechecks;

    public QueryJobRecheckPublisher(RabbitTemplate rabbitTemplate, long delayMs, int maxRechecks) {
        if (delayMs <= 0 || maxRechecks <= 0) {
            throw new IllegalArgumentException("recheck-delay-ms and max-rechecks must be positive");
        }
        this.rabbitTemplate = rabbitTemplate;
        this.delayMs = delayMs;
        this.maxRechecks = maxRechecks;
    }

    /** Whether a delivery already parked this many times has used up the recheck period. */
    public boolean isExhausted(int rechecks) {
        return rechecks >= maxRechecks;
    }

    /**
     * Parks the command and returns only once the broker has confirmed it, so
     * the caller can safely ack the original: at least one copy always exists.
     *
     * @throws org.springframework.amqp.AmqpException if it could not be parked
     */
    public void park(QueryCommand command, int recheck) {
        MessageProperties properties = new MessageProperties();
        properties.setCorrelationId(command.jobId().toString());
        properties.setExpiration(Long.toString(delayMs));
        properties.setHeader(RECHECK_HEADER, recheck);
        Message message = rabbitTemplate.getMessageConverter().toMessage(command, properties);
        AMQP.BasicProperties amqpProperties = new DefaultMessagePropertiesConverter()
                .fromMessageProperties(message.getMessageProperties(), StandardCharsets.UTF_8.name());

        rabbitTemplate.execute(channel -> {
            // A publish to a missing queue would be confirmed and then dropped.
            channel.queueDeclarePassive(QueryJobMessagingConfig.RECHECK_QUEUE);
            channel.confirmSelect();
            channel.basicPublish("", QueryJobMessagingConfig.RECHECK_QUEUE, amqpProperties, message.getBody());
            channel.waitForConfirmsOrDie(CONFIRM_TIMEOUT_MS);
            return null;
        });
    }
}
