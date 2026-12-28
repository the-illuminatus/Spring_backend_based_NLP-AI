package com.querypilot.rag;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Arrays;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Default configuration: no RAG component exists, so no embedding call is possible. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RagDisabledTest {

    @Autowired private ApplicationContext context;
    @Autowired private MockMvc mockMvc;

    @Test
    void noRagBeanExists() {
        assertThat(Arrays.stream(context.getBeanDefinitionNames()).map(context::getType).filter(Objects::nonNull)
                .map(Class::getName).filter(name -> name.startsWith("com.querypilot.rag."))).isEmpty();
    }

    @Test
    @WithMockUser
    void endpointAnswersLikeAnyUnknownPath() throws Exception {
        assertThat(statusOf("/api/v1/rag/preview")).isEqualTo(statusOf("/api/v1/no-such-endpoint")).isGreaterThanOrEqualTo(400);
    }

    private int statusOf(String path) throws Exception {
        return mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{\"question\":\"q\"}"))
                .andReturn().getResponse().getStatus();
    }
}
