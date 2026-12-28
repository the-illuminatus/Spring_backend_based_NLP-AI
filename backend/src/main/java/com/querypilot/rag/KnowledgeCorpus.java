package com.querypilot.rag;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The reviewed knowledge shipped with the application. Read once at startup; a malformed file fails
 * the startup (it is a packaging error, and needs no network to detect).
 */
@Component
@ConditionalOnProperty(prefix = "querypilot.rag", name = "enabled", havingValue = "true")
public class KnowledgeCorpus {

    static final String LOCATION = "rag/knowledge.yml";

    private final List<KnowledgeChunk> chunks;

    public KnowledgeCorpus() {
        this(load());
    }

    KnowledgeCorpus(List<KnowledgeChunk> chunks) {
        Set<String> ids = new HashSet<>();
        for (KnowledgeChunk chunk : chunks) {
            if (!ids.add(chunk.id())) {
                throw new IllegalArgumentException("Duplicate knowledge entry id: " + chunk.id());
            }
        }
        this.chunks = List.copyOf(chunks);
    }

    public List<KnowledgeChunk> chunks() {
        return chunks;
    }

    private static List<KnowledgeChunk> load() {
        try (InputStream in = new ClassPathResource(LOCATION).getInputStream()) {
            List<Map<String, Object>> entries = new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
            return entries.stream().map(KnowledgeCorpus::toChunk).toList();
        } catch (IOException ex) {
            throw new UncheckedIOException("Cannot read " + LOCATION, ex);
        }
    }

    @SuppressWarnings("unchecked")
    private static KnowledgeChunk toChunk(Map<String, Object> entry) {
        return new KnowledgeChunk((String) entry.get("id"), KnowledgeType.valueOf((String) entry.get("type")),
                (String) entry.get("title"), (String) entry.get("text"), (String) entry.get("question"),
                (String) entry.get("sql"), (List<String>) entry.get("tables"), (String) entry.get("source"));
    }
}
