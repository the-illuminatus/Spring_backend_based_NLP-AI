package com.querypilot.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Binds the RAG-1 switch and embedding settings (prefix {@code querypilot.rag}).
 * <p>
 * RAG components are gated on {@code enabled} with
 * {@code @ConditionalOnProperty(prefix = "querypilot.rag", name = "enabled", havingValue = "true")}.
 * When it is {@code false} (the default) the preview endpoint does not exist and no embedding call
 * is ever made. The traditional NL2SQL flow is the same either way. The API key, endpoint and
 * timeout are the existing ones in {@link GeminiConfig}.
 */
@Getter
@Setter
@Configuration
@ConfigurationProperties(prefix = "querypilot.rag")
public class RagProperties {

    private boolean enabled = false;

    /** Changing the model means re-recording the test vectors: vectors of different models are not comparable. */
    private String embeddingModel = "gemini-embedding-2";

    private int embeddingDimensions = 768;
}
