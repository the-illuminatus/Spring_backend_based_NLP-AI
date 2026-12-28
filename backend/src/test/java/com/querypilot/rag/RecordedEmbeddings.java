package com.querypilot.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.querypilot.config.GeminiConfig;
import com.querypilot.config.RagProperties;
import org.springframework.boot.restclient.RestTemplateBuilder;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * TEST SUPPORT: replays real {@code gemini-embedding-2} vectors, so retrieval tests need no network.
 * Vectors are keyed by the exact text sent to Gemini: changing a corpus title, text or question makes
 * the lookup fail until the vectors are recorded again (see {@link GeminiLiveRagTest}).
 */
final class RecordedEmbeddings extends GeminiEmbeddingClient {

    static final String RESOURCE = "/rag/recorded-embeddings.json";

    private final JsonNode vectors;
    int calls;

    RecordedEmbeddings() {
        super(unusedConfig(), new RagProperties(), new RestTemplateBuilder());
        try (InputStream in = RecordedEmbeddings.class.getResourceAsStream(RESOURCE)) {
            vectors = new ObjectMapper().readTree(in).get("vectors");
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static GeminiConfig unusedConfig() {
        GeminiConfig config = new GeminiConfig();
        config.setTimeout(1000); // the HTTP client is built but never used
        return config;
    }

    @Override
    List<float[]> embed(List<String> texts) {
        calls++;
        return texts.stream().map(text -> {
            JsonNode vector = vectors.get(text);
            if (vector == null) {
                throw new IllegalStateException("No recorded vector (re-record, see GeminiLiveRagTest) for: " + text);
            }
            return decode(vector.asText());
        }).toList();
    }

    static void write(Path file, RagProperties properties, Map<String, float[]> vectors) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode root = mapper.createObjectNode();
        root.put("model", properties.getEmbeddingModel());
        root.put("dimensions", properties.getEmbeddingDimensions());
        root.put("encoding", "base64 of big-endian float32");
        ObjectNode node = root.putObject("vectors");
        vectors.forEach((text, vector) -> node.put(text, encode(vector)));
        String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root).replace("\r\n", "\n");
        Files.writeString(file, json + "\n", StandardCharsets.UTF_8);
    }

    private static String encode(float[] vector) {
        ByteBuffer buffer = ByteBuffer.allocate(vector.length * Float.BYTES);
        for (float value : vector) {
            buffer.putFloat(value);
        }
        return Base64.getEncoder().encodeToString(buffer.array());
    }

    private static float[] decode(String base64) {
        ByteBuffer buffer = ByteBuffer.wrap(Base64.getDecoder().decode(base64));
        float[] vector = new float[buffer.remaining() / Float.BYTES];
        for (int i = 0; i < vector.length; i++) {
            vector[i] = buffer.getFloat();
        }
        return vector;
    }
}
