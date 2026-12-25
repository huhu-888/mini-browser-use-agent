package com.minibrowser.server.m3.run;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.sql.DriverManager;
import java.sql.Types;

import static org.assertj.core.api.Assertions.assertThat;

class RejectCountMigrationTest {

    @Test
    void startupUpgradesLegacyRejectCountWithoutResettingExistingRows() throws Exception {
        var schema = new ClassPathResource("db/schema.sql");
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:");
             var sql = connection.createStatement()) {
            ScriptUtils.executeSqlScript(connection, schema);
            sql.execute("ALTER TABLE agent_run ALTER COLUMN reject_count SET DATA TYPE SMALLINT");
            sql.execute("""
                    INSERT INTO agent_run (id, task_id, project_id, max_steps, budget_tokens, reject_count, created_at)
                    VALUES ('old-run', 'task', 'project', 10, 1000, 2, CURRENT_TIMESTAMP)
                    """);
            ScriptUtils.executeSqlScript(connection, schema);
            ScriptUtils.executeSqlScript(connection, schema);
            try (var row = sql.executeQuery("SELECT reject_count FROM agent_run WHERE id = 'old-run'")) {
                assertThat(row.getMetaData().getColumnType(1)).isEqualTo(Types.INTEGER);
                assertThat(row.next()).isTrue();
                assertThat(row.getInt(1)).isEqualTo(2);
            }
        }
    }
}
