package com.querypilot.query.job;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Scenario: {@code querypilot.messaging.enabled=false} (the default). The whole
 * application context must load with {@code spring-boot-starter-amqp} and
 * {@code spring-kafka} on the classpath but <b>no</b> broker connection factory
 * for either, and no connection attempt.
 */
@SpringBootTest
@ActiveProfiles("test")
class MessagingDisabledContextTest {

    @Autowired
    private ApplicationContext context;

    @Test
    void the_in_process_dispatcher_is_the_only_transport() {
        assertThat(context.getBeansOfType(QueryJobDispatcher.class)).hasSize(1);
        assertThat(context.getBean(QueryJobDispatcher.class)).isInstanceOf(InProcessQueryJobDispatcher.class);
        assertThat(context.getBeanNamesForType(RabbitQueryJobDispatcher.class)).isEmpty();
        assertThat(context.getBeanNamesForType(QueryJobRabbitConsumer.class)).isEmpty();
        assertThat(context.getBeanNamesForType(QueryJobMessagingConfig.class)).isEmpty();
    }

    @Test
    void the_no_op_event_emitter_is_active_and_no_kafka_beans_exist() {
        assertThat(context.getBeansOfType(QueryEventEmitter.class)).hasSize(1);
        assertThat(context.getBean(QueryEventEmitter.class)).isInstanceOf(NoOpQueryEventEmitter.class);
        assertThat(context.getBeanNamesForType(KafkaQueryEventEmitter.class)).isEmpty();
        assertThat(context.getBeanNamesForType(QueryLifecycleListener.class)).isEmpty();
        assertThat(context.getBeanNamesForType(QueryEventsKafkaConfig.class)).isEmpty();
    }

    @Test
    void no_broker_connection_factory_exists_for_rabbitmq_or_kafka() {
        assertThat(context.getBeanNamesForType(ConnectionFactory.class)).isEmpty();
        assertThat(context.getBeanNamesForType(KafkaTemplate.class)).isEmpty();
        assertThat(context.getBeanNamesForType(ProducerFactory.class)).isEmpty();
    }
}
