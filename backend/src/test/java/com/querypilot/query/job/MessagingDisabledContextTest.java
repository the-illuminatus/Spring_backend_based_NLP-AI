package com.querypilot.query.job;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Scenario: {@code querypilot.messaging.enabled=false} (the default). The whole
 * application context must load with {@code spring-boot-starter-amqp} on the
 * classpath but <b>no</b> RabbitMQ connection factory and no connection
 * attempt.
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
    void no_rabbitmq_connection_factory_exists() {
        assertThat(context.getBeanNamesForType(ConnectionFactory.class)).isEmpty();
    }
}
