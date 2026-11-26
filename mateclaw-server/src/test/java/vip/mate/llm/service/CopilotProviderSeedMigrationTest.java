package vip.mate.llm.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class CopilotProviderSeedMigrationTest {
    private static final String MIGRATION = "V206__copilot_sdk_provider.sql";
    private static final List<String> DIALECTS = List.of("h2", "mysql", "kingbase");

    @Test
    void upgradeFromVersion205AddsAnOptInCredentialFreeProviderAndPreservesExistingUserSettings() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:copilot_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE mate_model_provider (
                    provider_id VARCHAR(64) PRIMARY KEY,
                    name VARCHAR(128) NOT NULL,
                    api_key_prefix VARCHAR(32),
                    chat_model VARCHAR(64),
                    api_key VARCHAR(256),
                    base_url VARCHAR(512),
                    generate_kwargs TEXT,
                    is_custom BOOLEAN NOT NULL DEFAULT FALSE,
                    is_local BOOLEAN NOT NULL DEFAULT FALSE,
                    support_model_discovery BOOLEAN NOT NULL DEFAULT FALSE,
                    support_connection_check BOOLEAN NOT NULL DEFAULT FALSE,
                    freeze_url BOOLEAN NOT NULL DEFAULT FALSE,
                    require_api_key BOOLEAN NOT NULL DEFAULT TRUE,
                    auth_type VARCHAR(16) NOT NULL DEFAULT 'api_key',
                    enabled BOOLEAN NOT NULL DEFAULT FALSE,
                    create_time TIMESTAMP NOT NULL,
                    update_time TIMESTAMP NOT NULL
                )
                """);

        ClassPathResource migration = new ClassPathResource("db/migration/h2/" + MIGRATION);
        var upgrade = Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration/h2")
                .baselineOnMigrate(true)
                .baselineVersion("205")
                .load()
                .migrate();
        assertEquals(1, upgrade.migrationsExecuted);
        var firstRun = jdbc.queryForMap("SELECT * FROM mate_model_provider WHERE provider_id = 'copilot'");

        assertEquals("GitHub Copilot", firstRun.get("name"));
        assertEquals("CopilotChatModel", firstRun.get("chat_model"));
        assertEquals("sdk-runtime", firstRun.get("auth_type"));
        assertFalse((Boolean) firstRun.get("require_api_key"));
        assertTrue((Boolean) firstRun.get("support_model_discovery"));
        assertFalse((Boolean) firstRun.get("support_connection_check"));
        assertFalse((Boolean) firstRun.get("enabled"));
        assertNull(firstRun.get("api_key"));
        assertNull(firstRun.get("base_url"));

        jdbc.update("UPDATE mate_model_provider SET enabled = TRUE, api_key = ?, base_url = ? WHERE provider_id = 'copilot'",
                "user-token", "https://configured.example");
        new ResourceDatabasePopulator(migration).execute(dataSource);

        var rerun = jdbc.queryForMap("SELECT * FROM mate_model_provider WHERE provider_id = 'copilot'");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM mate_model_provider WHERE provider_id = 'copilot'", Integer.class));
        assertTrue((Boolean) rerun.get("enabled"));
        assertEquals("user-token", rerun.get("api_key"));
        assertEquals("https://configured.example", rerun.get("base_url"));
    }

    @Test
    void migrationDoesNotReplaceAnExistingCustomProviderWithTheReservedId() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:copilot_custom_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE mate_model_provider (
                    provider_id VARCHAR(64) PRIMARY KEY,
                    name VARCHAR(128) NOT NULL,
                    api_key_prefix VARCHAR(32),
                    chat_model VARCHAR(64),
                    api_key VARCHAR(256),
                    base_url VARCHAR(512),
                    generate_kwargs TEXT,
                    is_custom BOOLEAN NOT NULL DEFAULT FALSE,
                    is_local BOOLEAN NOT NULL DEFAULT FALSE,
                    support_model_discovery BOOLEAN NOT NULL DEFAULT FALSE,
                    support_connection_check BOOLEAN NOT NULL DEFAULT FALSE,
                    freeze_url BOOLEAN NOT NULL DEFAULT FALSE,
                    require_api_key BOOLEAN NOT NULL DEFAULT TRUE,
                    auth_type VARCHAR(16) NOT NULL DEFAULT 'api_key',
                    enabled BOOLEAN NOT NULL DEFAULT FALSE,
                    create_time TIMESTAMP NOT NULL,
                    update_time TIMESTAMP NOT NULL
                )
                """);
        jdbc.update("""
                INSERT INTO mate_model_provider (
                    provider_id, name, api_key_prefix, chat_model, api_key, base_url,
                    generate_kwargs, is_custom, is_local, support_model_discovery,
                    support_connection_check, freeze_url, require_api_key, auth_type,
                    enabled, create_time, update_time
                ) VALUES (
                    'copilot', 'Private provider', 'custom-', 'OpenAiChatModel',
                    'private-key', 'https://private.example', '{"temperature":0.2}',
                    TRUE, FALSE, TRUE, TRUE, FALSE, TRUE, 'api_key', TRUE,
                    CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
                )
                """);

        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/h2/" + MIGRATION)).execute(dataSource);

        var preserved = jdbc.queryForMap("SELECT * FROM mate_model_provider WHERE provider_id = 'copilot'");
        assertEquals("Private provider", preserved.get("name"));
        assertEquals("OpenAiChatModel", preserved.get("chat_model"));
        assertEquals("private-key", preserved.get("api_key"));
        assertEquals("https://private.example", preserved.get("base_url"));
        assertEquals("{\"temperature\":0.2}", preserved.get("generate_kwargs"));
        assertTrue((Boolean) preserved.get("is_custom"));
    }

    @Test
    void allDialectMigrationsExistAndDoNotSeedCredentialsOrModels() throws Exception {
        for (String dialect : DIALECTS) {
            ClassPathResource migration =
                    new ClassPathResource("db/migration/" + dialect + "/" + MIGRATION);
            assertTrue(migration.exists(), "Missing " + dialect + " migration");
            String sql = read(migration).toLowerCase();
            assertFalse(sql.contains("insert into mate_model_config"), dialect + " migration seeds a model");
            assertFalse(sql.contains("user-token"), dialect + " migration contains a credential");
        }
    }

    @Test
    void localizedFreshInstallSeedsAddCopilotWithoutAddingAModel() throws Exception {
        List<String> seeds =
                List.of(
                        "db/data-en.sql",
                        "db/data-zh.sql",
                        "db/data-mysql-en.sql",
                        "db/data-mysql-zh.sql",
                        "db/data-kingbase-en.sql",
                        "db/data-kingbase-zh.sql");
        for (String path : seeds) {
            String sql = read(new ClassPathResource(path));
            int modelSection = sql.toLowerCase().indexOf("mate_model_config");
            assertTrue(modelSection >= 0, path + " has no model section");
            int copilotRow = sql.substring(0, modelSection).indexOf("'copilot'");
            assertTrue(copilotRow >= 0, path);
            assertFalse(sql.substring(modelSection).contains("'copilot'"), path);
            int statementStart = sql.lastIndexOf("mate_model_provider", copilotRow);
            int statementEnd = sql.indexOf(';', copilotRow);
            String statement = sql.substring(statementStart, statementEnd);
            assertTrue(statement.contains("'CopilotChatModel'"), path);
            assertTrue(statement.contains("FALSE, FALSE, TRUE, FALSE, TRUE, FALSE, 'sdk-runtime'"), path);
            assertFalse(statement.contains(", api_key,"), path);
            assertFalse(statement.contains("base_url"), path);
            assertFalse(statement.contains("oauth_access_token"), path);
        }
    }

    private String read(ClassPathResource resource) throws Exception {
        try (var input = resource.getInputStream()) {
            return new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }
}
