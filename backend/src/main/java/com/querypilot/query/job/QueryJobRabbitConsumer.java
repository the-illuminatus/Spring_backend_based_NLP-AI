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
 * dead-letters it to {@code query.process.dlq} and the job, if still
 * unclaimed, is marked {@code FAILED}. If this worker had already claimed the
 * job, it is marked {@code FAILED} and dead-lettered straight away, because a
 * claimed job is never run again.
 *
 * <p>A delivery for a job that <b>another worker holds</b> (JOB-1) is not a
 * failure. It may be a harmless duplicate, or the only remaining message of a
 * crashed worker, and neither the {@code redelivered} flag nor the database
 * tells which. It is parked and looked at again by
 * {@link QueryJobRecheckPublisher}: normally the job has finished by then and
 * the message is acked. Only if the job is still {@code RUNNING} after the
 * whole recheck period is it treated as abandoned: {@code FAILED} + dead-letter.
 */
@Component
@ConditionalOnProperty(prefix = "querypilot.messaging", name = "enabled", havingValue = "true")
public class QueryJobRabbitConsumer {

    private static final Logger log = LoggerFactory.getLogger(QueryJobRabbitConsumer.class);

    private final QueryJobProcessor processor;
    private final QueryJobRecheckPublisher recheckPublisher;

    public QueryJobRabbitConsumer(QueryJobProcessor processor, QueryJobRecheckPublisher recheckPublisher) {
        this.processor = processor;
        this.recheckPublisher = recheckPublisher;
    }

    @RabbitListener(queues = QueryJobMessagingConfig.QUEUE, ackMode = "MANUAL")
    public void onQueryCommand(QueryCommand command,
                               Channel channel,
                               @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag,
                               @Header(name = AmqpHeaders.REDELIVERED, required = false) Boolean redelivered,
                               @Header(name = QueryJobRecheckPublisher.RECHECK_HEADER, required = false) Integer rechecks)
            throws IOException {

        UUID jobId = command.jobId();
        try {
            QueryJobProcessor.Outcome outcome = processor.process(jobId, command.question());
            if (outcome == QueryJobProcessor.Outcome.HELD_BY_ANOTHER_WORKER
                    && !parkOrFinish(command, rechecks == null ? 0 : rechecks)) {
                channel.basicNack(deliveryTag, false, false);
                return;
            }
            channel.basicAck(deliveryTag, false);
            log.debug("Acked query job {}", jobId);
        } catch (ClaimedJobFailedException ex) {
            log.error("Query job {} failed after it was claimed; dead-lettering to {}",
                    jobId, QueryJobMessagingConfig.DEAD_LETTER_QUEUE, ex);
            channel.basicNack(deliveryTag, false, false);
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

    /**
     * Handles a delivery for a job another worker holds.
     *
     * @return {@code true} if the delivery can be acked (it was parked, or the
     *         job has finished); {@code false} if the job was abandoned and the
     *         message must be dead-lettered
     */
    private boolean parkOrFinish(QueryCommand command, int rechecks) {
        UUID jobId = command.jobId();
        if (!recheckPublisher.isExhausted(rechecks)) {
            recheckPublisher.park(command, rechecks + 1);
            log.info("Query job {} is held by another worker; delivery parked (recheck {})", jobId, rechecks + 1);
            return true;
        }
        if (!processor.failAbandoned(jobId, ApplicationConstants.QUERY_JOB_PROCESSING_FAILED_MESSAGE)) {
            return true;
        }
        log.error("Query job {} still RUNNING after {} rechecks; presumed abandoned, dead-lettering to {}",
                jobId, rechecks, QueryJobMessagingConfig.DEAD_LETTER_QUEUE);
        return false;
    }
}
