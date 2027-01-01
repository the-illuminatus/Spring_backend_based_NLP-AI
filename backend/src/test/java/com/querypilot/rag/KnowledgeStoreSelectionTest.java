package com.querypilot.rag;

import com.querypilot.config.RagProperties;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Which index {@code querypilot.rag.store} selects, and which settings stop the application from starting. */
class KnowledgeStoreSelectionTest {

    private static final String PASSWORD = "not-a-real-password";

    @Configuration
    @EnableConfigurationProperties
    @Import({RagProperties.class, KnowledgeCorpus.class, InMemoryKnowledgeIndex.class, PgKnowledgeIndex.class})
    static class Config {
        @Bean
        GeminiEmbeddingClient embeddingClient() {
            return mock(GeminiEmbeddingClient.class);
        }
    }

    private final ApplicationContextRunner ragOff = new ApplicationContextRunner().withUserConfiguration(Config.class)
            .withPropertyValues("spring.datasource.url=jdbc:postgresql://localhost:5432/querypilot");
    private final ApplicationContextRunner ragOn = ragOff.withPropertyValues("querypilot.rag.enabled=true");
    private final ApplicationContextRunner postgres = ragOn.withPropertyValues(
            "querypilot.rag.store=postgres",
            "querypilot.rag.postgres.url=jdbc:postgresql://127.0.0.1:1/querypilot_rag",
            "querypilot.rag.postgres.username=qp_rag_app",
            "querypilot.rag.postgres.password=" + PASSWORD);

    @Test
    void defaultStoreIsInMemory() {
        ragOn.run(context -> {
            assertThat(context).getBean(KnowledgeIndex.class).isInstanceOf(InMemoryKnowledgeIndex.class);
            assertThat(context.getBean(RagProperties.class).getStore()).isEqualTo(RagProperties.Store.CLASSPATH);
        });
    }

    @Test
    void postgresStoreCreatesOnlyThePostgresIndexAndNoDataSourceBean() {
        HikariDataSource[] pool = new HikariDataSource[1];
        postgres.run(context -> {
            assertThat(context).getBean(KnowledgeIndex.class).isInstanceOf(PgKnowledgeIndex.class);
            assertThat(context).doesNotHaveBean(DataSource.class);
            pool[0] = (HikariDataSource) ReflectionTestUtils.getField(context.getBean(PgKnowledgeIndex.class), "pool");
            assertThat(pool[0].getMaximumPoolSize()).isEqualTo(3);
            assertThat(pool[0].getMinimumIdle()).isZero();
            assertThat(pool[0].isClosed()).isFalse();
        });
        assertThat(pool[0].isClosed()).as("closed with the application").isTrue();
    }

    @Test
    void ragOffCreatesNoIndexEvenWithPostgresSelected() {
        postgres.withPropertyValues("querypilot.rag.enabled=false")
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(KnowledgeIndex.class));
    }

    @Test
    void unknownStoreIsRejected() {
        ragOn.withPropertyValues("querypilot.rag.store=mysql").run(context -> assertThat(context).hasFailed()
                .getFailure().rootCause().hasMessageContaining("Store.mysql"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            embedding-dimensions | 1536                                                     | embedding-dimensions must be 768
            postgres.url         | ''                                                       | postgres.url must be set
            postgres.username    | ''                                                       | postgres.username must be set
            postgres.password    | ''                                                       | postgres.password must be set
            postgres.url         | jdbc:h2:mem:x                                            | must be a valid jdbc:postgresql: URL
            postgres.url         | jdbc:postgresql://127.0.0.1:1/                           | must name a database
            postgres.url         | jdbc:postgresql://127.0.0.1:1/x?user=me&password=private | must not contain a user or password
            postgres.url         | jdbc:postgresql://127.0.0.1:1/x?socketTimeout=0          | must not set connectTimeout or socketTimeout
            postgres.url         | jdbc:postgresql://127.0.0.1:5432/querypilot              | points to the operational database
            postgres.url         | jdbc:postgresql://LOCALHOST/querypilot?ssl=false         | points to the operational database
            postgres.url         | jdbc:postgresql:querypilot                               | points to the operational database
            postgres.url         | jdbc:postgresql://127.0.0.1:1/x?PGDBNAME=querypilot      | uses the same database name
            postgres.url         | jdbc:postgresql://my-computer:5432/querypilot            | uses the same database name
            """)
    void invalidSettingStopsTheApplicationWithoutShowingValues(String setting, String value, String expected) {
        postgres.withPropertyValues("querypilot.rag." + setting + "=" + value).run(context -> {
            assertThat(context).hasFailed();
            Throwable root = NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure());
            assertThat(root).isInstanceOf(IllegalStateException.class).hasMessageContaining(expected);
            assertThat(root.getMessage()).doesNotContain(PASSWORD, "private", "127.0.0.1", "my-computer");
        });
    }

    @Test
    void operationalUrlWithoutDatabaseNameMeansTheUserName() {
        postgres.withPropertyValues("spring.datasource.url=jdbc:postgresql://localhost/",
                        "spring.datasource.username=querypilot_rag")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void anotherDatabaseOnTheSameServerIsAllowed() {
        postgres.withPropertyValues("spring.datasource.url=jdbc:postgresql://127.0.0.1:1/querypilot")
                .run(context -> assertThat(context).hasNotFailed());
    }
}
