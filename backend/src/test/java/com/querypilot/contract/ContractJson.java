package com.querypilot.contract;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * Golden-file comparison for the Boot 3.2.4 API contract baseline.
 *
 * <p><b>Comparison rule (owner decision 4):</b> the complete field set must
 * match, object key order is ignored, array order is significant. Implemented
 * with Jackson tree equality, which also distinguishes value types: a string
 * is never equal to a number, {@code 12.50} is not equal to {@code 12.5}
 * (exact decimals), and {@code null} is not equal to an absent field.
 *
 * <p><b>Placeholders</b> in golden files stand for values the server generates
 * and a test cannot fix:
 * <ul>
 *   <li>{@value #SERVER_TIMESTAMP}: must be a JSON string in ISO local
 *       date-time form (no offset, 0–9 fraction digits) that parses as a
 *       {@link LocalDateTime} within the request's time window;</li>
 *   <li>{@value #NON_NEGATIVE_INTEGER}: must be an integral JSON number ≥ 0;</li>
 *   <li>{@value #ANY_UUID}: must be a JSON string that parses as a UUID.</li>
 * </ul>
 * Timestamps are checked, then replaced by the placeholder; they are never
 * reformatted or normalised (owner decision 2). Test-specific values are
 * substituted into golden files as {@code ${name}} before parsing.
 */
final class ContractJson {

    static final String CONTENT_TYPE = "application/json";
    static final String SERVER_TIMESTAMP = "<<server-local-date-time>>";
    static final String NON_NEGATIVE_INTEGER = "<<non-negative-integer>>";
    static final String ANY_UUID = "<<uuid>>";

    /** ISO local date-time as written by the formatter: seconds always present, 0–9 fraction digits, no zone. */
    static final Pattern ISO_LOCAL_DATE_TIME =
            Pattern.compile("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,9})?$");

    /** Security headers recorded separately from the JSON body contract (owner decision 7). */
    static final List<String> SECURITY_HEADERS = List.of("Cache-Control", "Pragma", "Expires",
            "X-Content-Type-Options", "X-Frame-Options", "X-XSS-Protection", "Strict-Transport-Security", "Vary");

    private static final ObjectMapper TREE = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));

    private ContractJson() {
    }

    static JsonNode parse(String json) {
        try {
            return TREE.readTree(json);
        } catch (IOException ex) {
            throw new AssertionError("Not valid JSON: " + json, ex);
        }
    }

    static JsonNode golden(String name, Map<String, String> variables) {
        String text;
        try (InputStream in = new ClassPathResource("contract/" + name).getInputStream()) {
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new AssertionError("Golden file missing: contract/" + name, ex);
        }
        for (Map.Entry<String, String> variable : variables.entrySet()) {
            text = text.replace("${" + variable.getKey() + "}", variable.getValue());
        }
        assertThat(text).as("unresolved variable in golden file %s", name).doesNotContain("${");
        return parse(text);
    }

    /**
     * Asserts that {@code actualBody} matches the golden file exactly, apart from
     * placeholders, and returns the normalised actual tree (placeholders put back)
     * so callers can compare two responses with each other.
     */
    static JsonNode assertMatchesGolden(String goldenName, Map<String, String> variables, String actualBody,
                                        LocalDateTime windowStart, LocalDateTime windowEnd) {
        JsonNode expected = golden(goldenName, variables);
        JsonNode actual = parse(actualBody);
        JsonNode normalised = normalise(expected, actual, "$", windowStart, windowEnd);
        if (!strictlyEqual(expected, normalised)) {
            fail("Response does not match golden file contract/%s%n  expected: %s%n  actual:   %s",
                    goldenName, expected, actual);
        }
        return normalised;
    }

    static JsonNode assertMatchesGolden(String goldenName, String actualBody,
                                        LocalDateTime windowStart, LocalDateTime windowEnd) {
        return assertMatchesGolden(goldenName, Map.of(), actualBody, windowStart, windowEnd);
    }

    /**
     * Contract equality: same node types, object field sets equal regardless of
     * key order, arrays equal in order, numbers equal by type and exact textual
     * value (so {@code 12.50} differs from {@code 12.5} and {@code 12} from
     * {@code 12.0}). Jackson's own {@code DecimalNode.equals} ignores scale, so it
     * is not used for numbers.
     */
    static boolean strictlyEqual(JsonNode expected, JsonNode actual) {
        if (expected.getNodeType() != actual.getNodeType()) {
            return false;
        }
        if (expected.isNumber()) {
            return expected.numberType() == actual.numberType()
                    && expected.numberValue().toString().equals(actual.numberValue().toString());
        }
        if (expected.isObject()) {
            if (expected.size() != actual.size()) {
                return false;
            }
            Iterator<Map.Entry<String, JsonNode>> it = expected.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> field = it.next();
                JsonNode other = actual.get(field.getKey());
                if (other == null || !strictlyEqual(field.getValue(), other)) {
                    return false;
                }
            }
            return true;
        }
        if (expected.isArray()) {
            if (expected.size() != actual.size()) {
                return false;
            }
            for (int i = 0; i < expected.size(); i++) {
                if (!strictlyEqual(expected.get(i), actual.get(i))) {
                    return false;
                }
            }
            return true;
        }
        return expected.equals(actual);
    }

    /** Content-Type is part of every contract test; asserted exactly as captured on Boot 3.2.4. */
    static void assertJsonContentType(MockHttpServletResponse response) {
        assertThat(response.getHeaderValues("Content-Type")).as("Content-Type").containsExactly(CONTENT_TYPE);
    }

    static void assertNoLocation(MockHttpServletResponse response) {
        assertThat(response.getHeaderValues("Location")).as("Location header").isEmpty();
    }

    /** The selected security headers, as a JSON object (multi-valued headers as arrays, absent as null). */
    static JsonNode securityHeaders(MockHttpServletResponse response) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        for (String name : SECURITY_HEADERS) {
            List<Object> values = response.getHeaderValues(name);
            if (values.isEmpty()) {
                node.putNull(name);
            } else if (values.size() == 1) {
                node.put(name, String.valueOf(values.get(0)));
            } else {
                ArrayNode array = node.putArray(name);
                values.forEach(value -> array.add(String.valueOf(value)));
            }
        }
        return node;
    }

    private static JsonNode normalise(JsonNode expected, JsonNode actual, String path,
                                      LocalDateTime windowStart, LocalDateTime windowEnd) {
        if (expected.isTextual() && expected.textValue().startsWith("<<") && expected.textValue().endsWith(">>")) {
            checkPlaceholder(expected.textValue(), actual, path, windowStart, windowEnd);
            return TextNode.valueOf(expected.textValue());
        }
        if (expected.isObject() && actual.isObject()) {
            Map<String, JsonNode> fields = new LinkedHashMap<>();
            Iterator<Map.Entry<String, JsonNode>> it = actual.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> field = it.next();
                JsonNode expectedChild = expected.get(field.getKey());
                fields.put(field.getKey(), expectedChild == null ? field.getValue()
                        : normalise(expectedChild, field.getValue(), path + "." + field.getKey(), windowStart, windowEnd));
            }
            ObjectNode copy = JsonNodeFactory.instance.objectNode();
            copy.setAll(fields);
            return copy;
        }
        if (expected.isArray() && actual.isArray()) {
            ArrayNode copy = JsonNodeFactory.instance.arrayNode();
            for (int i = 0; i < actual.size(); i++) {
                copy.add(i < expected.size()
                        ? normalise(expected.get(i), actual.get(i), path + "[" + i + "]", windowStart, windowEnd)
                        : actual.get(i));
            }
            return copy;
        }
        return actual;
    }

    private static void checkPlaceholder(String placeholder, JsonNode actual, String path,
                                         LocalDateTime windowStart, LocalDateTime windowEnd) {
        switch (placeholder) {
            case SERVER_TIMESTAMP -> {
                assertThat(actual.isTextual()).as("%s must be a JSON string, was %s", path, actual).isTrue();
                String text = actual.textValue();
                assertThat(text).as("%s format", path).matches(ISO_LOCAL_DATE_TIME);
                LocalDateTime value;
                try {
                    value = LocalDateTime.parse(text);
                } catch (DateTimeParseException ex) {
                    throw new AssertionError(path + " is not a LocalDateTime: " + text, ex);
                }
                assertThat(value).as("%s within the request window", path).isBetween(windowStart, windowEnd);
            }
            case NON_NEGATIVE_INTEGER -> {
                assertThat(actual.isIntegralNumber()).as("%s must be an integral number, was %s", path, actual).isTrue();
                assertThat(actual.longValue()).as(path).isGreaterThanOrEqualTo(0);
            }
            case ANY_UUID -> {
                assertThat(actual.isTextual()).as("%s must be a JSON string, was %s", path, actual).isTrue();
                assertThat(UUID.fromString(actual.textValue()).toString()).as(path).isEqualTo(actual.textValue());
            }
            default -> fail("Unknown placeholder %s at %s", placeholder, path);
        }
    }
}
