package com.querypilot.query.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.kafka.core.KafkaTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Phase 3 / M0: Kafka lifecycle events ({@code querypilot.events.kafka.enabled})
 * are switched independently of the RabbitMQ job transport
 * ({@code querypilot.messaging.enabled}); unset, the Kafka switch follows the
 * RabbitMQ one. The two single-switch modes stay covered, unchanged, by
 * {@link MessagingDispatchWiringTest}.
 */
class KafkaEventsSwitchWiringTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(QueryJobProcessor.class, () -> mock(QueryJobProcessor.class))
            .withBean(RabbitTemplate.class, () -> mock(RabbitTemplate.class))
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .withBean(QueryJobAsyncConfig.EXECUTOR_BEAN, AsyncTaskExecutor.class, () -> mock(AsyncTaskExecutor.class))
            .withUserConfiguration(Candidates.class)
            .withPropertyValues(
                    "spring.rabbitmq.listener.simple.auto-startup=false",
                    "spring.kafka.listener.auto-startup=false",
                    "spring.kafka.admin.auto-create=false");

    @Configuration
    @Import({InProcessQueryJobDispatcher.class, RabbitQueryJobDispatcher.class, QueryJobRabbitConsumer.class,
            QueryJobMessagingConfig.class, NoOpQueryEventEmitter.class, KafkaQueryEventEmitter.class,
            QueryLifecycleListener.class, QueryEventsKafkaConfig.class})
    static class Candidates {
    }

    @Test
    void rabbitmq_on_kafka_off_dispatches_over_rabbitmq_without_any_kafka_bean() {
        runner.withPropertyValues("querypilot.messaging.enabled=true", "querypilot.events.kafka.enabled=false")
                .run(context -> {
                    assertThat(context).hasSingleBean(RabbitQueryJobDispatcher.class);
                    assertThat(context).hasSingleBean(QueryJobRabbitConsumer.class);
                    assertThat(context).hasSingleBean(NoOpQueryEventEmitter.class);
                    assertThat(context).doesNotHaveBean(InProcessQueryJobDispatcher.class);
                    assertKafkaAbsent(context);
                    assertSingleDispatcherAndEmitter(context);
                });
    }

    @Test
    void rabbitmq_off_kafka_on_runs_in_process_and_publishes_events_to_kafka() {
        runner.withPropertyValues("querypilot.messaging.enabled=false", "querypilot.events.kafka.enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(InProcessQueryJobDispatcher.class);
                    assertThat(context).hasSingleBean(KafkaQueryEventEmitter.class);
                    assertThat(context).hasSingleBean(QueryLifecycleListener.class);
                    assertThat(context).hasSingleBean(KafkaTemplate.class);
                    assertThat(context).hasBean("queryEventsTopic");
                    assertThat(context).doesNotHaveBean(NoOpQueryEventEmitter.class);
                    assertThat(context).doesNotHaveBean(RabbitQueryJobDispatcher.class);
                    assertThat(context).doesNotHaveBean(QueryJobRabbitConsumer.class);
                    assertThat(context).doesNotHaveBean(QueryJobMessagingConfig.class);
                    assertSingleDispatcherAndEmitter(context);
                });
    }

    @Test
    void kafka_switch_unset_follows_the_messaging_switch_when_on() {
        runner.withPropertyValues("querypilot.messaging.enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(KafkaQueryEventEmitter.class);
                    assertThat(context).hasSingleBean(QueryLifecycleListener.class);
                    assertThat(context).doesNotHaveBean(NoOpQueryEventEmitter.class);
                    assertSingleDispatcherAndEmitter(context);
                });
    }

    @Test
    void kafka_switch_unset_follows_the_messaging_switch_when_off_or_absent() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(NoOpQueryEventEmitter.class);
            assertKafkaAbsent(context);
            assertSingleDispatcherAndEmitter(context);
        });
        runner.withPropertyValues("querypilot.messaging.enabled=false").run(context -> {
            assertThat(context).hasSingleBean(NoOpQueryEventEmitter.class);
            assertKafkaAbsent(context);
        });
    }

    @Test
    void both_switches_explicitly_on_matches_the_phase_2_enabled_mode() {
        runner.withPropertyValues("querypilot.messaging.enabled=true", "querypilot.events.kafka.enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(RabbitQueryJobDispatcher.class);
                    assertThat(context).hasSingleBean(KafkaQueryEventEmitter.class);
                    assertThat(context).hasSingleBean(QueryLifecycleListener.class);
                    assertSingleDispatcherAndEmitter(context);
                });
    }

    private static void assertKafkaAbsent(org.springframework.boot.test.context.assertj.AssertableApplicationContext context) {
        assertThat(context).doesNotHaveBean(KafkaQueryEventEmitter.class);
        assertThat(context).doesNotHaveBean(QueryLifecycleListener.class);
        assertThat(context).doesNotHaveBean(QueryEventsKafkaConfig.class);
        assertThat(context).doesNotHaveBean(KafkaTemplate.class);
    }

    private static void assertSingleDispatcherAndEmitter(
            org.springframework.boot.test.context.assertj.AssertableApplicationContext context) {
        assertThat(context).hasNotFailed();
        assertThat(context.getBeansOfType(QueryJobDispatcher.class)).hasSize(1);
        assertThat(context.getBeansOfType(QueryEventEmitter.class)).hasSize(1);
    }
}
