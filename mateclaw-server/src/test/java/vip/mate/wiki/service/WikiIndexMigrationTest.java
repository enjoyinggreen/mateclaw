package vip.mate.wiki.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import vip.mate.wiki.model.WikiChunkEntity;
import vip.mate.wiki.model.WikiPageEntity;
import vip.mate.wiki.repository.WikiChunkMapper;
import vip.mate.wiki.repository.WikiPageMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class WikiIndexMigrationTest {
    private static final byte[] LEGACY_VECTOR = {0, 0, (byte) 128, 63, 0, 0, 0, 64};
    private static final String IDENTITY = "a".repeat(64);
    private static final String SOURCE_HASH = "b".repeat(64);

    @Test
    void cleanH2SchemaSupportsNullableProvenanceAndLegacyReads() throws Exception {
        JdbcDataSource source = h2Source();
        try {
            flyway(source, null).migrate();
            try (Connection connection = source.getConnection()) {
                assertNullableProvenance(connection);
                insertLegacyRows(connection);
                assertLegacyRowsUnchanged(connection);
            }
        } finally {
            dropInMemorySchema(source);
        }
    }

    @Test
    void h2UpgradePreservesVectorBlobsAndRoundTripsProvenanceThroughMappers() throws Exception {
        JdbcDataSource source = h2Source();
        try {
            flyway(source, "203").migrate();
            try (Connection connection = source.getConnection()) {
                insertLegacyRows(connection);
            }
            flyway(source, null).migrate();
            try (Connection connection = source.getConnection()) {
                assertNullableProvenance(connection);
                assertLegacyRowsUnchanged(connection);
            }
            MybatisConfiguration config = new MybatisConfiguration();
            config.setEnvironment(new Environment("test", new JdbcTransactionFactory(), source));
            config.addMapper(WikiChunkMapper.class);
            config.addMapper(WikiPageMapper.class);
            try (var session = new MybatisSqlSessionFactoryBuilder().build(config).openSession(true)) {
                WikiChunkMapper chunks = session.getMapper(WikiChunkMapper.class);
                WikiPageMapper pages = session.getMapper(WikiPageMapper.class);
                WikiChunkEntity chunk = chunks.selectById(91001L);
                WikiPageEntity page = pages.selectById(92001L);
                chunk.setEmbeddingIdentity(IDENTITY);
                chunk.setEmbeddingDimensions(2);
                chunk.setEmbeddingSourceHash(SOURCE_HASH);
                page.setEmbeddingIdentity(IDENTITY);
                page.setEmbeddingDimensions(2);
                page.setEmbeddingSourceHash(SOURCE_HASH);
                chunks.updateById(chunk);
                pages.updateById(page);
                WikiChunkEntity storedChunk = chunks.selectById(91001L);
                WikiPageEntity storedPage = pages.selectById(92001L);
                assertEquals(IDENTITY, storedChunk.getEmbeddingIdentity());
                assertEquals(SOURCE_HASH, storedChunk.getEmbeddingSourceHash());
                assertEquals(2, storedChunk.getEmbeddingDimensions());
                assertEquals(IDENTITY, storedPage.getEmbeddingIdentity());
                assertEquals(SOURCE_HASH, storedPage.getEmbeddingSourceHash());
                assertEquals(2, storedPage.getEmbeddingDimensions());
                assertArrayEquals(LEGACY_VECTOR, storedChunk.getEmbedding());
                assertArrayEquals(LEGACY_VECTOR, storedPage.getEmbedding());
            }
        } finally {
            dropInMemorySchema(source);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"h2", "mysql", "kingbase"})
    void dialectScriptsPreserveOldRowsInH2CompatibilityModes(String dialect) throws Exception {
        String mode = "kingbase".equals(dialect) ? "PostgreSQL" : "MySQL";
        try (Connection connection = DriverManager.getConnection(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=" + mode)) {
            assertDoesNotThrow(() -> migrateMinimalSchema(connection, dialect));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "kingbase"})
    @EnabledIfEnvironmentVariable(named = "WIKI_INDEX_MIGRATION_NATIVE", matches = "true")
    void nativeDialectUpgradeRequiresExplicitDisposableDatabase(String dialect) throws Exception {
        String prefix = "mysql".equals(dialect) ? "WIKI_INDEX_MYSQL" : "WIKI_INDEX_POSTGRES";
        String url = System.getenv(prefix + "_URL");
        assertNotNull(url, "Explicit disposable database URL required");
        try (Connection connection = DriverManager.getConnection(url,
                System.getenv(prefix + "_USER"), System.getenv(prefix + "_PASSWORD"))) {
            for (String table : List.of("mate_wiki_page", "mate_wiki_chunk", "mate_model_config")) {
                try (var metadata = connection.getMetaData().getTables(
                        connection.getCatalog(), connection.getSchema(), table, new String[]{"TABLE"})) {
                    assertFalse(metadata.next(), "Use an empty disposable database only: " + table);
                }
            }
            try {
                migrateMinimalSchema(connection, dialect);
            } finally {
                try (var statement = connection.createStatement()) {
                    statement.execute("DROP TABLE IF EXISTS mate_wiki_page");
                    statement.execute("DROP TABLE IF EXISTS mate_wiki_chunk");
                    statement.execute("DROP TABLE IF EXISTS mate_model_config");
                }
            }
        }
    }

    private void migrateMinimalSchema(Connection connection, String dialect) throws Exception {
        String blobType = "kingbase".equals(dialect) ? "BYTEA" : "BLOB";
        try (var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE mate_model_config (id BIGINT PRIMARY KEY, model_name VARCHAR(128))");
            for (String table : List.of("mate_wiki_page", "mate_wiki_chunk")) {
                statement.execute("CREATE TABLE " + table + " (id BIGINT PRIMARY KEY, content TEXT,"
                        + " embedding " + blobType + ", embedding_model VARCHAR(64),"
                        + " embedding_text_version VARCHAR(32))");
                try (var insert = connection.prepareStatement("INSERT INTO " + table
                        + " VALUES (1,'legacy text',?,'old-model','v1')")) {
                    insert.setBytes(1, LEGACY_VECTOR);
                    insert.executeUpdate();
                }
            }
            for (String file : List.of("V204__embedding_family.sql", "V205__wiki_embedding_provenance.sql")) {
                String sql = Files.readString(Path.of("src/main/resources/db/migration", dialect, file));
                for (String command : sql.split(";")) {
                    if (!command.isBlank()) statement.execute(command);
                }
            }
            assertNullableProvenance(connection);
            for (String table : List.of("mate_wiki_page", "mate_wiki_chunk")) {
                try (var rows = statement.executeQuery("SELECT content,embedding,embedding_model,"
                        + "embedding_text_version,embedding_identity,embedding_dimensions,embedding_source_hash FROM "
                        + table + " WHERE id=1")) {
                    assertTrue(rows.next());
                    assertEquals("legacy text", rows.getString(1));
                    assertArrayEquals(LEGACY_VECTOR, rows.getBytes(2));
                    assertEquals("old-model", rows.getString(3));
                    assertEquals("v1", rows.getString(4));
                    assertNull(rows.getString(5));
                    assertNull(rows.getObject(6));
                    assertNull(rows.getString(7));
                }
            }
        }
    }

    private void assertNullableProvenance(Connection connection) throws SQLException {
        for (String table : List.of("mate_wiki_page", "mate_wiki_chunk")) {
            for (String column : List.of("embedding_identity", "embedding_dimensions", "embedding_source_hash")) {
                try (var statement = connection.createStatement();
                     var rows = statement.executeQuery(
                        "SELECT is_nullable,character_maximum_length FROM information_schema.columns"
                                + " WHERE LOWER(table_name)='" + table + "' AND LOWER(column_name)='" + column + "'")) {
                    assertTrue(rows.next(), table + "." + column + " must exist");
                    assertEquals("YES", rows.getString(1));
                    if (!column.equals("embedding_dimensions")) assertEquals(64, rows.getInt(2));
                }
            }
        }
    }

    private void insertLegacyRows(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute("""
                    INSERT INTO mate_wiki_chunk
                    (id,kb_id,raw_id,ordinal,content,char_count,start_offset,end_offset,content_hash,
                     create_time,update_time,embedding_model,embedding_text_version)
                    VALUES (91001,1,1,0,'legacy chunk',12,0,12,'hash',CURRENT_TIMESTAMP,
                            CURRENT_TIMESTAMP,'old-model','v1')
                    """);
            statement.execute("""
                    INSERT INTO mate_wiki_page
                    (id,kb_id,slug,title,content,create_time,update_time,embedding_model,embedding_text_version)
                    VALUES (92001,1,'legacy','Legacy','legacy page',CURRENT_TIMESTAMP,
                            CURRENT_TIMESTAMP,'old-model','v1')
                    """);
            for (String table : List.of("mate_wiki_page", "mate_wiki_chunk")) {
                try (var update = connection.prepareStatement("UPDATE " + table + " SET embedding=?")) {
                    update.setBytes(1, LEGACY_VECTOR);
                    update.executeUpdate();
                }
            }
        }
    }

    private void assertLegacyRowsUnchanged(Connection connection) throws SQLException {
        for (String table : List.of("mate_wiki_page", "mate_wiki_chunk")) {
            try (var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT content,embedding,embedding_model,"
                         + "embedding_text_version,embedding_identity,embedding_dimensions,embedding_source_hash FROM "
                         + table)) {
                assertTrue(rows.next());
                assertTrue(rows.getString(1).startsWith("legacy "));
                assertArrayEquals(LEGACY_VECTOR, rows.getBytes(2));
                assertEquals("old-model", rows.getString(3));
                assertEquals("v1", rows.getString(4));
                assertNull(rows.getString(5));
                assertNull(rows.getObject(6));
                assertNull(rows.getString(7));
            }
        }
    }

    private JdbcDataSource h2Source() {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        return source;
    }

    private Flyway flyway(JdbcDataSource source, String target) {
        var config = Flyway.configure().dataSource(source).locations("classpath:db/migration/h2")
                .placeholderReplacement(false);
        if (target != null) config.target(target);
        return config.load();
    }

    private void dropInMemorySchema(JdbcDataSource source) throws SQLException {
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            statement.execute("DROP ALL OBJECTS");
        }
    }
}
