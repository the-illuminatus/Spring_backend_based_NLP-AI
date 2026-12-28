package com.querypilot.prompt;

import com.querypilot.dto.response.ColumnMetadataResponse;
import com.querypilot.dto.response.ForeignKeyResponse;
import com.querypilot.dto.response.MetadataResponse;
import com.querypilot.dto.response.PrimaryKeyResponse;
import com.querypilot.dto.response.SchemaMetadataResponse;
import com.querypilot.dto.response.TableMetadataResponse;
import com.querypilot.service.MetadataService;

import java.util.ArrayList;
import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * TEST SUPPORT: fixed schema metadata for prompt tests. {@code public} mirrors QueryPilot's own
 * tables (no foreign keys, as in the real database); {@code sample} covers the formatting branches
 * those tables do not reach (composite key, foreign keys, a view, a table without a primary key).
 */
public final class MetadataFixtures {

    private MetadataFixtures() {
    }

    /** A {@link MetadataService} that behaves like the real one: a shallow listing, then per-table detail. */
    public static MetadataService metadataService() {
        MetadataResponse full = metadata();
        MetadataService service = mock(MetadataService.class);
        List<SchemaMetadataResponse> shallow = new ArrayList<>();
        for (SchemaMetadataResponse schema : full.getSchemas()) {
            shallow.add(SchemaMetadataResponse.builder().schemaName(schema.getSchemaName())
                    .tables(namesOnly(schema.getTables())).views(namesOnly(schema.getViews())).build());
            for (List<TableMetadataResponse> group : List.of(schema.getTables(), schema.getViews())) {
                for (TableMetadataResponse table : group) {
                    when(service.getTableMetadata(schema.getSchemaName(), table.getTableName())).thenReturn(table);
                }
            }
        }
        when(service.getDatabaseMetadata()).thenReturn(MetadataResponse.builder()
                .databaseProductName(full.getDatabaseProductName())
                .databaseProductVersion(full.getDatabaseProductVersion())
                .schemas(shallow).build());
        return service;
    }

    public static MetadataResponse metadata() {
        return MetadataResponse.builder()
                .databaseProductName("PostgreSQL")
                .databaseProductVersion("17.0")
                .schemas(List.of(
                        SchemaMetadataResponse.builder().schemaName("public").tables(List.of(
                                table("query_history", "TABLE", "id",
                                        "id:int8", "executed_at:timestamp", "execution_time_ms:int8",
                                        "generated_sql:text", "question:text", "row_count:int4",
                                        "status:varchar", "user_email:varchar"),
                                table("query_job", "TABLE", "id",
                                        "id:int8", "completed_at:timestamp?", "created_at:timestamp",
                                        "error_message:text?", "job_id:uuid", "question:text",
                                        "result_json:text?", "started_at:timestamp?", "status:varchar",
                                        "user_email:varchar"),
                                table("saved_queries", "TABLE", "id",
                                        "id:int8", "created_at:timestamp", "generated_sql:text",
                                        "question:text", "title:varchar", "updated_at:timestamp",
                                        "user_email:varchar"),
                                table("users", "TABLE", "id",
                                        "id:int8", "active:bool", "authentication_provider:varchar",
                                        "created_at:timestamp", "email:varchar", "first_name:varchar",
                                        "last_name:varchar", "password:varchar", "role:varchar",
                                        "updated_at:timestamp", "username:varchar"))).build(),
                        SchemaMetadataResponse.builder().schemaName("sample")
                                .tables(List.of(parent(), child(), table("no_key", "TABLE", null, "note:text?")))
                                .views(List.of(table("child_view", "VIEW", null, "a:int4?", "naïve_ü:text?")))
                                .build()))
                .build();
    }

    private static TableMetadataResponse parent() {
        TableMetadataResponse table = table("parent", "TABLE", null, "a:int4", "b:int4");
        table.setPrimaryKey(PrimaryKeyResponse.builder().constraintName("parent_pkey")
                .columnNames(List.of("a", "b")).build());
        return table;
    }

    private static TableMetadataResponse child() {
        TableMetadataResponse table = table("child", "TABLE", "id", "id:int8", "a:int4", "b:int4");
        table.setForeignKeys(List.of(ForeignKeyResponse.builder().constraintName("child_parent_fk")
                .columnNames(List.of("a", "b")).referencedSchema("sample").referencedTable("parent")
                .referencedColumnNames(List.of("a", "b")).build()));
        return table;
    }

    /** Column spec: {@code name:type}, with a trailing {@code ?} for a nullable column. */
    private static TableMetadataResponse table(String name, String type, String key, String... columns) {
        List<ColumnMetadataResponse> list = new ArrayList<>();
        for (String spec : columns) {
            boolean nullable = spec.endsWith("?");
            String[] parts = (nullable ? spec.substring(0, spec.length() - 1) : spec).split(":");
            list.add(ColumnMetadataResponse.builder().columnName(parts[0]).dataType(parts[1])
                    .nullable(nullable).ordinalPosition(list.size() + 1).build());
        }
        return TableMetadataResponse.builder().tableName(name).tableType(type).columns(list)
                .primaryKey(key == null ? null : PrimaryKeyResponse.builder().constraintName(name + "_pkey")
                        .columnNames(List.of(key)).build())
                .build();
    }

    private static List<TableMetadataResponse> namesOnly(List<TableMetadataResponse> tables) {
        return tables.stream().map(t -> TableMetadataResponse.builder()
                .tableName(t.getTableName()).tableType(t.getTableType()).build()).toList();
    }
}
