package com.querypilot.contract;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.querypilot.query.job.KafkaQueryEventEmitter;
import com.querypilot.query.job.QueryCommand;
import com.querypilot.query.job.QueryEvent;
import com.querypilot.query.job.QueryEventType;
import com.querypilot.query.job.QueryJobMessagingConfig;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Wire-format contract for the two broker messages (Phase 3 / M2, experiment E4).
 * Expected values were recorded from Spring Boot 3.2.4 before the platform
 * migration and must stay byte-identical across it:
 * <ul>
 *   <li>the Kafka {@link QueryEvent} JSON, as published by
 *       {@link KafkaQueryEventEmitter} with the application's {@link ObjectMapper};</li>
 *   <li>the RabbitMQ {@link QueryCommand} message (body and headers), as written by
 *       the converter {@link QueryJobMessagingConfig} declares, and its consumption
 *       through the same converter, as the {@code @RabbitListener} does (the argument
 *       type is inferred from the listener method).</li>
 * </ul>
 * No broker is involved: this pins the payloads, not delivery.
 */
@SpringBootTest
@ActiveProfiles("test")
class MessagingPayloadContractTest {

    private static final UUID JOB_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final Instant AT = Instant.parse("2026-01-02T03:04:05.123456789Z");

    @Autowired
    private ObjectMapper objectMapper;

    @SuppressWarnings("unchecked")
    private String publishedKafkaPayload(QueryEvent event) {
        KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
        when(kafkaTemplate.send(anyString(), anyString(), anyString())).thenReturn(new CompletableFuture<>());
        new KafkaQueryEventEmitter(kafkaTemplate, objectMapper).emit(event);
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(kafkaTemplate).send(eq("query.events"), eq(JOB_ID.toString()), payload.capture());
        return payload.getValue();
    }

    @Test
    void kafka_query_requested_event_json() {
        assertThat(publishedKafkaPayload(new QueryEvent(QueryEventType.QUERY_REQUESTED, JOB_ID, AT, null, null)))
                .isEqualTo("{\"eventType\":\"QUERY_REQUESTED\",\"jobId\":\"11111111-2222-3333-4444-555555555555\","
                        + "\"timestamp\":\"2026-01-02T03:04:05.123456789Z\"}");
    }

    @Test
    void kafka_query_completed_event_json() {
        assertThat(publishedKafkaPayload(new QueryEvent(QueryEventType.QUERY_COMPLETED, JOB_ID, AT, 7, null)))
                .isEqualTo("{\"eventType\":\"QUERY_COMPLETED\",\"jobId\":\"11111111-2222-3333-4444-555555555555\","
                        + "\"timestamp\":\"2026-01-02T03:04:05.123456789Z\",\"rowCount\":7}");
    }

    @Test
    void kafka_query_failed_event_json() {
        assertThat(publishedKafkaPayload(new QueryEvent(QueryEventType.QUERY_FAILED, JOB_ID, AT, null,
                "The query could not be processed. Please try again.")))
                .isEqualTo("{\"eventType\":\"QUERY_FAILED\",\"jobId\":\"11111111-2222-3333-4444-555555555555\","
                        + "\"timestamp\":\"2026-01-02T03:04:05.123456789Z\","
                        + "\"errorMessage\":\"The query could not be processed. Please try again.\"}");
    }

    private MessageConverter rabbitConverter() {
        return new QueryJobMessagingConfig().queryJobMessageConverter(objectMapper);
    }

    @Test
    void rabbit_query_command_message_body_and_headers() {
        Message message = rabbitConverter().toMessage(
                new QueryCommand(JOB_ID, "How many saved queries are there?"), new MessageProperties());
        MessageProperties props = message.getMessageProperties();

        assertThat(new String(message.getBody(), StandardCharsets.UTF_8))
                .isEqualTo("{\"jobId\":\"11111111-2222-3333-4444-555555555555\","
                        + "\"question\":\"How many saved queries are there?\"}");
        assertThat(props.getContentType()).isEqualTo("application/json");
        assertThat(props.getContentEncoding()).isEqualTo("UTF-8");
        assertThat(props.getContentLength()).isEqualTo(message.getBody().length);
        assertThat(new TreeMap<>(props.getHeaders()))
                .isEqualTo(new TreeMap<>(Map.of("__TypeId__", "com.querypilot.query.job.QueryCommand")));
    }

    @Test
    void rabbit_query_command_written_by_boot_3_2_4_is_consumed_unchanged() {
        // The exact message Boot 3.2.4 publishes (body + headers recorded above).
        MessageProperties props = new MessageProperties();
        props.setContentType("application/json");
        props.setContentEncoding("UTF-8");
        props.setHeader("__TypeId__", "com.querypilot.query.job.QueryCommand");
        props.setInferredArgumentType(QueryCommand.class); // what @RabbitListener does for its parameter
        Message published = new Message(("{\"jobId\":\"11111111-2222-3333-4444-555555555555\","
                + "\"question\":\"How many saved queries are there?\"}").getBytes(StandardCharsets.UTF_8), props);

        assertThat(rabbitConverter().fromMessage(published))
                .isEqualTo(new QueryCommand(JOB_ID, "How many saved queries are there?"));
    }
}
