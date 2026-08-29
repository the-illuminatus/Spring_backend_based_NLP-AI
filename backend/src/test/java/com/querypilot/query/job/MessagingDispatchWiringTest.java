package com.querypilot.query.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.task.AsyncTaskExecutor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * The transport and event emitter are selected by
 * {@code querypilot.messaging.enabled}: exactly one {@link QueryJobDispatcher}
 * and exactly one {@link QueryEventEmitter} are ever active, and the RabbitMQ +
 * Kafka components exist only when enabled.
 */
class MessagingDispatchWiringTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(QueryJobProcessor.class, () -> mock(QueryJobProcessor.class))
            .withBean(RabbitTemplate.class, () -> mock(RabbitTemplate.class))
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .withBean(QueryJobAsyncConfig.EXECUTOR_BEAN, AsyncTaskExecutor.class, () -> mock(AsyncTaskExecutor.class))
            .withUserConfiguration(DispatchCandidates.class);

    @Configuration
    @Import({InProcessQueryJobDispatcher.class, RabbitQueryJobDispatcher.class, QueryJobRabbitConsumer.class,
            QueryJobMessagingConfig.class, NoOpQueryEventEmitter.class, KafkaQueryEventEmitter.class,
            QueryLifecycleListener.class, QueryEventsKafkaConfig.class})
    static class DispatchCandidates {
    }

    @Test
    void baseline_mode_wires_the_in_process_dispatcher_and_no_op_emitter_only() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(InProcessQueryJobDispatcher.class);
            assertThat(context).hasSingleBean(NoOpQueryEventEmitter.class);
            assertThat(context).doesNotHaveBean(RabbitQueryJobDispatcher.class);
            assertThat(context).doesNotHaveBean(QueryJobRabbitConsumer.class);
            assertThat(context).doesNotHaveBean(QueryJobMessagingConfig.class);
            assertThat(context).doesNotHaveBean(KafkaQueryEventEmitter.class);
            assertThat(context).doesNotHaveBean(QueryLifecycleListener.class);
            assertThat(context).doesNotHaveBean(QueryEventsKafkaConfig.class);
            assertThat(context.getBeansOfType(QueryJobDispatcher.class)).hasSize(1);
            assertThat(context.getBeansOfType(QueryEventEmitter.class)).hasSize(1);
        });
    }

    @Test
    void enabled_mode_wires_rabbit_and_kafka_components() {
        runner.withPropertyValues(
                        "querypilot.messaging.enabled=true",
                        "spring.rabbitmq.listener.simple.auto-startup=false",
                        "spring.kafka.listener.auto-startup=false",
                        "spring.kafka.admin.auto-create=false")
                .run(context -> {
                    assertThat(context).hasSingleBean(RabbitQueryJobDispatcher.class);
                    assertThat(context).hasSingleBean(QueryJobRabbitConsumer.class);
                    assertThat(context).hasSingleBean(KafkaQueryEventEmitter.class);
                    assertThat(context).hasSingleBean(QueryLifecycleListener.class);
                    assertThat(context).doesNotHaveBean(InProcessQueryJobDispatcher.class);
                    assertThat(context).doesNotHaveBean(NoOpQueryEventEmitter.class);
                    assertThat(context).hasBean("queryProcessQueue");
                    assertThat(context).hasBean("queryProcessDeadLetterQueue");
                    assertThat(context).hasBean("queryEventsTopic");
                    assertThat(context.getBeansOfType(QueryJobDispatcher.class)).hasSize(1);
                    assertThat(context.getBeansOfType(QueryEventEmitter.class)).hasSize(1);
                });
    }
}
