package com.querypilot.config;

import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Decides whether query lifecycle events are published to Kafka (Phase 3 / M0).
 * <p>
 * Kafka events have their own switch, {@value #KAFKA_EVENTS_PROPERTY}, separate
 * from the RabbitMQ job transport ({@value #MESSAGING_PROPERTY}):
 * <ul>
 *   <li>if {@value #KAFKA_EVENTS_PROPERTY} is set, it wins;</li>
 *   <li>if it is not set, it follows {@value #MESSAGING_PROPERTY} (default
 *       {@code false}), which keeps the Phase 2 behaviour: one switch turns on
 *       both RabbitMQ and Kafka.</li>
 * </ul>
 * The default is resolved here, not only as a YAML placeholder, so it holds for
 * every environment, including contexts built without {@code application.yml}.
 * <p>
 * Use {@link Enabled} on Kafka components and {@link Disabled} on their no-op
 * replacements; exactly one of the two matches.
 */
public abstract class KafkaEventsCondition extends SpringBootCondition {

    public static final String KAFKA_EVENTS_PROPERTY = "querypilot.events.kafka.enabled";
    public static final String MESSAGING_PROPERTY = "querypilot.messaging.enabled";

    /** Whether Kafka lifecycle events are enabled in this environment. */
    public static boolean isEnabled(Environment environment) {
        Boolean explicit = environment.getProperty(KAFKA_EVENTS_PROPERTY, Boolean.class);
        if (explicit != null) {
            return explicit;
        }
        return environment.getProperty(MESSAGING_PROPERTY, Boolean.class, false);
    }

    private static String reason(Environment environment) {
        return environment.containsProperty(KAFKA_EVENTS_PROPERTY)
                ? KAFKA_EVENTS_PROPERTY + " is set explicitly"
                : KAFKA_EVENTS_PROPERTY + " is not set; following " + MESSAGING_PROPERTY;
    }

    abstract boolean matchWhenEnabled();

    @Override
    public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
        Environment environment = context.getEnvironment();
        boolean enabled = isEnabled(environment);
        String message = "Kafka query events " + (enabled ? "enabled" : "disabled") + " (" + reason(environment) + ")";
        return enabled == matchWhenEnabled()
                ? ConditionOutcome.match(message)
                : ConditionOutcome.noMatch(message);
    }

    /** Matches when Kafka lifecycle events are enabled. */
    public static class Enabled extends KafkaEventsCondition {
        @Override
        boolean matchWhenEnabled() {
            return true;
        }
    }

    /** Matches when Kafka lifecycle events are disabled. */
    public static class Disabled extends KafkaEventsCondition {
        @Override
        boolean matchWhenEnabled() {
            return false;
        }
    }
}
