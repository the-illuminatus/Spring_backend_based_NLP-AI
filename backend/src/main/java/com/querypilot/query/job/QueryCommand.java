package com.querypilot.query.job;

import java.util.UUID;

/**
 * Message published to the {@code query.process} queue: "process this already
 * persisted query job". The {@code jobId} is also set as the AMQP
 * {@code correlationId} of the message.
 */
public record QueryCommand(UUID jobId, String question) {
}
