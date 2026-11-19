package vip.mate.llm.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import vip.mate.exception.MateClawException;
import vip.mate.llm.event.ModelConfigChangedEvent;
import vip.mate.llm.model.ModelConfigEntity;
import vip.mate.llm.repository.ModelConfigMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class ModelConfigRagTypeTest {
    private final ObjectMapper json = new ObjectMapper()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private final List<Object> events = new ArrayList<>();
    private SqlSession session;
    private ModelConfigService service;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("""
                CREATE TABLE mate_model_config (
                  id BIGINT PRIMARY KEY, name VARCHAR(128), provider VARCHAR(128),
                  model_name VARCHAR(256), description VARCHAR(256), temperature DOUBLE,
                  max_tokens INT, max_input_tokens INT, request_timeout_seconds INT,
                  top_p DOUBLE, enable_search BOOLEAN, search_strategy VARCHAR(32),
                  builtin BOOLEAN, enabled BOOLEAN, is_default BOOLEAN,
                  model_type VARCHAR(32), modalities VARCHAR(512),
                  create_time TIMESTAMP, update_time TIMESTAMP, deleted INT DEFAULT 0)
                """);
        new ResourceDatabasePopulator(new ClassPathResource(
                "db/migration/h2/V204__embedding_family.sql")).execute(source);
        MybatisConfiguration config = new MybatisConfiguration();
        config.setEnvironment(new Environment("test", new JdbcTransactionFactory(), source));
        config.addMapper(ModelConfigMapper.class);
        session = new MybatisSqlSessionFactoryBuilder().build(config).openSession(true);
        ApplicationEventPublisher publisher = events::add;
        service = new ModelConfigService(session.getMapper(ModelConfigMapper.class), publisher,
                mock(ModelCapabilityService.class));
    }

    @AfterEach
    void tearDown() {
        if (session != null) session.close();
        jdbc.execute("DROP ALL OBJECTS");
    }

    @Test
    void rejectsUnsupportedFamilyBeforePersisting() throws Exception {
        ModelConfigEntity embedding = model(1, "embedding", "opaque-alias", "other");

        assertThrows(MateClawException.class, () -> service.createModel(embedding));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM mate_model_config", Integer.class));
        assertTrue(events.isEmpty());
    }

    @Test
    void persistsExplicitFamilyForAnAliasAndPublishesInvalidationOnEdit() throws Exception {
        ModelConfigEntity embedding = model(1, "embedding", "opaque-alias", "qwen3");
        service.createModel(embedding);
        assertEquals("qwen3", jdbc.queryForObject(
                "SELECT embedding_family FROM mate_model_config WHERE id=1", String.class));
        assertFalse(service.getModel(1L).getIsDefault(), "Embedding cannot become a chat default");

        ModelConfigEntity update = model(1, "embedding", "opaque-alias", "generic");
        service.updateModel(update);
        assertEquals("generic", jdbc.queryForObject(
                "SELECT embedding_family FROM mate_model_config WHERE id=1", String.class));
        assertTrue(events.stream().anyMatch(event -> event instanceof ModelConfigChangedEvent changed
                && "model-updated".equals(changed.reason())));
    }

    @Test
    void rejectsEmbeddingFamilyOnChatAndOnPartialChatUpdate() throws Exception {
        assertThrows(MateClawException.class,
                () -> service.createModel(model(1, "chat", "chat", "qwen3")));
        insert(2, "chat", "chat", false);
        ModelConfigEntity update = model(2, null, "chat", "qwen3");
        assertThrows(MateClawException.class, () -> service.updateModel(update));
    }

    @Test
    void rejectsEmbeddingChatDefaultThroughAllMutationPaths() throws Exception {
        insert(1, "embedding", "vectors", false);
        assertThrows(MateClawException.class, () -> service.setDefaultModel(1L));
        assertThrows(MateClawException.class, () -> service.setDefaultModel("local", "vectors"));
        ModelConfigEntity create = model(2, "embedding", "vectors-2", null);
        create.setIsDefault(true);
        assertThrows(MateClawException.class, () -> service.createModel(create));
        ModelConfigEntity update = model(1, null, "vectors", null);
        update.setIsDefault(true);
        assertThrows(MateClawException.class, () -> service.updateModel(update));
    }

    @Test
    void automaticDefaultAndPinnedLookupsExcludeEmbeddingsButKeepLegacyChat() throws Exception {
        insert(1, "embedding", "a-vectors", false);
        service.createModel(model(2, null, "z-legacy", null));
        assertEquals(2L, service.getDefaultModel().getId());
        assertEquals(2L, service.getPrimaryChatModelByProvider("local").getId());
        assertEquals(2L, service.resolveModel("a-vectors").getId());
        assertNull(service.findEnabledModel("local", "a-vectors"));
        assertEquals(2L, service.findEnabledModel("local", "z-legacy").getId());
        assertEquals(List.of(2L), service.listEnabledModels().stream().map(ModelConfigEntity::getId).toList());
        assertEquals(2, service.listModelsByProvider("local").size(), "Admin catalog retains embeddings");
    }

    @Test
    void providerPrimaryIgnoresLegacyEmbeddingDefaultAndAcceptsNullChatType() {
        insert(1, "embedding", "vectors", true);
        insert(2, null, "legacy", false);
        assertEquals(2L, service.getPrimaryChatModelByProvider("local").getId());
        assertNull(service.getDefaultModelByProvider("local"));
        assertNull(jdbc.queryForObject(
                "SELECT embedding_family FROM mate_model_config WHERE id=2", String.class));
    }

    private ModelConfigEntity model(long id, String type, String name, String family) throws Exception {
        ModelConfigEntity entity = new ModelConfigEntity();
        entity.setId(id);
        entity.setName(name);
        entity.setModelName(name);
        entity.setProvider("local");
        entity.setModelType(type);
        entity.setIsDefault(false);
        entity.setEnabled(true);
        json.readerForUpdating(entity).readValue(json.writeValueAsString(
                java.util.Collections.singletonMap("embeddingFamily", family)));
        return entity;
    }

    private void insert(long id, String type, String name, boolean isDefault) {
        jdbc.update("""
                INSERT INTO mate_model_config
                (id,name,model_name,provider,model_type,enabled,is_default,builtin)
                VALUES (?,?,?,'local',?,true,?,false)
                """, id, name, name, type, isDefault);
    }
}
