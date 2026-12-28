package com.querypilot.contract;

import com.querypilot.query.job.QueryJobProcessor;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.mock.http.MockHttpOutputMessage;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

/**
 * TEST SUPPORT: the two writers that produce query-result JSON in the application.
 * <ul>
 *   <li>{@link #v1(Object)}: the Spring MVC converter that writes synchronous V1 responses.</li>
 *   <li>{@link #job(Object)}: the mapper held by {@link QueryJobProcessor}, which writes the
 *       asynchronous {@code result_json}. It is located by type (Jackson 2 or Jackson 3) so the same
 *       test runs before and after remediation.</li>
 * </ul>
 */
final class ResultWriters {

    private final RequestMappingHandlerAdapter handlerAdapter;
    private final Object jobMapper;

    ResultWriters(RequestMappingHandlerAdapter handlerAdapter, QueryJobProcessor processor) {
        this.handlerAdapter = handlerAdapter;
        this.jobMapper = jobMapperOf(processor);
    }

    static Object jobMapperOf(QueryJobProcessor processor) {
        for (Field f : QueryJobProcessor.class.getDeclaredFields()) {
            String type = f.getType().getName();
            if (type.startsWith("tools.jackson.databind.") || type.equals("com.fasterxml.jackson.databind.ObjectMapper")) {
                try {
                    f.setAccessible(true);
                    return f.get(processor);
                } catch (IllegalAccessException ex) {
                    throw new IllegalStateException(ex);
                }
            }
        }
        throw new IllegalStateException("QueryJobProcessor has no Jackson mapper field");
    }

    Object jobMapper() {
        return jobMapper;
    }

    @SuppressWarnings("unchecked")
    HttpMessageConverter<Object> v1Converter(Class<?> type) {
        for (HttpMessageConverter<?> c : handlerAdapter.getMessageConverters()) {
            if (c.canWrite(type, MediaType.APPLICATION_JSON)) {
                return (HttpMessageConverter<Object>) c;
            }
        }
        throw new IllegalStateException("no JSON converter for " + type);
    }

    String v1(Object value) {
        try {
            MockHttpOutputMessage m = new MockHttpOutputMessage();
            v1Converter(value.getClass()).write(value, MediaType.APPLICATION_JSON, m);
            return m.getBodyAsString(StandardCharsets.UTF_8);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    String job(Object value) {
        try {
            Method write = jobMapper.getClass().getMethod("writeValueAsString", Object.class);
            return (String) write.invoke(jobMapper, value);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
