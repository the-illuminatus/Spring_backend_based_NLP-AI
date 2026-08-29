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
 * The transport is selected by {@code querypilot.messaging.enabled}: exactly one
 * {@link QueryJobDispatcher} is ever active, and the RabbitMQ consumer + queues
 * exist only when enabled.
 */
class MessagingDispatchWiringTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(QueryJobProcessor.class, () -> mock(QueryJobProcessor.class))
            .withBean(RabbitTemplate.class, () -> mock(RabbitTemplate.class))
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .withBean(QueryJobAsyncConfig.EXECUTOR_BEAN, AsyncTaskExecutor.class, () -> mock(AsyncTaskExecutor.class))
            .withUserConfiguration(DispatchCandidates.class);

    @Configuration
    @Import({InProcessQueryJobDispatcher.class, RabbitQueryJobDispatcher.class,
            QueryJobRabbitConsumer.class, QueryJobMessagingConfig.class})
    static class DispatchCandidates {
    }

    @Test
    void baseline_mode_wires_only_the_in_process_dispatcher() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(InProcessQueryJobDispatcher.class);
            assertThat(context).doesNotHaveBean(RabbitQueryJobDispatcher.class);
            assertThat(context).doesNotHaveBean(QueryJobRabbitConsumer.class);
            assertThat(context).doesNotHaveBean(QueryJobMessagingConfig.class);
            assertThat(context.getBeansOfType(QueryJobDispatcher.class)).hasSize(1);
        });
    }

    @Test
    void enabled_mode_wires_the_rabbit_dispatcher_consumer_and_queues() {
        runner.withPropertyValues(
                        "querypilot.messaging.enabled=true",
                        "spring.rabbitmq.listener.simple.auto-startup=false")
                .run(context -> {
                    assertThat(context).hasSingleBean(RabbitQueryJobDispatcher.class);
                    assertThat(context).hasSingleBean(QueryJobRabbitConsumer.class);
                    assertThat(context).doesNotHaveBean(InProcessQueryJobDispatcher.class);
                    assertThat(context).hasBean("queryProcessQueue");
                    assertThat(context).hasBean("queryProcessDeadLetterQueue");
                    assertThat(context.getBeansOfType(QueryJobDispatcher.class)).hasSize(1);
                });
    }
}
