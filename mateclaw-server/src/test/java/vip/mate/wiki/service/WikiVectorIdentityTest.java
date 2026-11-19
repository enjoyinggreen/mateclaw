package vip.mate.wiki.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import vip.mate.llm.embedding.EmbeddingModelFactory;
import vip.mate.llm.model.ModelConfigEntity;
import vip.mate.llm.model.ModelProviderEntity;
import vip.mate.llm.service.ModelConfigService;
import vip.mate.llm.service.ModelProviderService;
import vip.mate.system.repository.SystemSettingMapper;
import vip.mate.wiki.WikiProperties;
import vip.mate.wiki.model.WikiKnowledgeBaseEntity;
import vip.mate.wiki.model.WikiChunkEntity;
import vip.mate.wiki.model.WikiPageEntity;
import vip.mate.wiki.model.WikiRawMaterialEntity;
import vip.mate.wiki.repository.WikiChunkMapper;
import vip.mate.wiki.repository.WikiPageMapper;
import vip.mate.wiki.repository.WikiRawMaterialMapper;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WikiVectorIdentityTest {
    private WikiEmbeddingService service;
    private ModelConfigEntity model;
    private ModelProviderEntity provider;
    private ModelProviderService providers;
    private WikiRawMaterialMapper raws;

    @BeforeEach
    void setUp() {
        model = new ModelConfigEntity();
        model.setId(9L);
        model.setProvider("local");
        model.setModelName("alias");
        model.setModelType("embedding");
        model.setEnabled(true);
        provider = new ModelProviderEntity();
        provider.setProviderId("local");
        provider.setBaseUrl("http://LOCALHOST:8000/v1/");
        providers = mock(ModelProviderService.class);
        when(providers.isProviderConfigured("local")).thenReturn(true);
        lenient().when(providers.getProviderConfig("local")).thenReturn(provider);
        lenient().when(providers.readProviderGenerateKwargs(provider)).thenReturn(Map.of("dimensions", 2));
        var models = mock(ModelConfigService.class);
        when(models.getModel(9L)).thenReturn(model);
        var factory = mock(EmbeddingModelFactory.class);
        when(factory.build(model)).thenReturn(mock(EmbeddingModel.class));
        when(factory.baseUrlFor(model)).thenAnswer(invocation -> provider.getBaseUrl());
        var kbs = mock(WikiKnowledgeBaseService.class);
        WikiKnowledgeBaseEntity kb = new WikiKnowledgeBaseEntity();
        kb.setEmbeddingModelId(9L);
        when(kbs.getById(7L)).thenReturn(kb);
        raws = mock(WikiRawMaterialMapper.class);
        service = new WikiEmbeddingService(mock(WikiChunkMapper.class), mock(WikiPageMapper.class),
                raws, new WikiProperties(), factory, models, kbs,
                mock(SystemSettingMapper.class), providers, new WikiEmbeddingInputBuilder());
    }

    @Test
    void resolvedIdentitySeparatesEndpointModelFamilyAndRequestedDimensions() {
        String original = identity();
        assertTrue(original.matches("[0-9a-f]{64}"));
        assertEquals(9L, service.resolveForKb(7L).modelConfigId());
        provider.setBaseUrl("http://localhost:8000/v1");
        assertEquals(original, identity(), "Equivalent endpoints must be canonicalized");
        provider.setBaseUrl("http://localhost:8001/v1");
        assertNotEquals(original, identity());
        provider.setBaseUrl("http://localhost:8000/v1");
        model.setModelName("other");
        assertNotEquals(original, identity());
        model.setModelName("alias");
        model.setEmbeddingFamily("qwen3");
        assertNotEquals(original, identity());
        model.setEmbeddingFamily("generic");
        assertEquals(original, identity(), "Null family is generic");
        when(providers.readProviderGenerateKwargs(provider)).thenReturn(Map.of("dimensions", 3));
        assertNotEquals(original, identity());
    }

    @Test
    void credentialsDoNotAffectVectorSpaceIdentity() {
        String original = identity();
        provider.setApiKey("fixture-only-rotated-key");
        assertEquals(original, identity());
    }

    @Test
    void sourceHashUsesExactPageAndMetadataPrefixedChunkInputAndRejectsCrossKbRaw() {
        WikiPageEntity page = new WikiPageEntity();
        page.setTitle("Title");
        page.setSummary("Summary");
        page.setContent("Body");
        assertEquals(WikiEmbeddingIdentity.sourceHash("# Title\n\nSummary\n\nBody"),
                service.currentPageSourceHash(page));
        WikiChunkEntity chunk = new WikiChunkEntity();
        chunk.setKbId(7L);
        chunk.setRawId(42L);
        chunk.setContent("Body");
        chunk.setHeaderBreadcrumb("Section");
        WikiRawMaterialEntity raw = new WikiRawMaterialEntity();
        raw.setId(42L);
        raw.setKbId(7L);
        raw.setTitle("Source title");
        when(raws.selectById(42L)).thenReturn(raw);
        assertEquals(WikiEmbeddingIdentity.sourceHash("Source: Source title\nSection: Section\n\nBody"),
                service.currentChunkSourceHash(chunk));
        raw.setKbId(8L);
        assertNull(service.currentChunkSourceHash(chunk));
        when(raws.selectById(42L)).thenReturn(null);
        assertNull(service.currentChunkSourceHash(chunk));
    }

    @Test
    void compatibilityRequiresIdentityDimensionsAndExactSourceInput() {
        String identity = identity();
        String source = WikiEmbeddingIdentity.sourceHash("Source: Title\nSection: A\n\nsame body");
        float[] vector = {1, 2};
        assertTrue(compatible(identity, vector, identity, 2, vector, source, source));
        model.setModelName("another-vector-space");
        assertFalse(compatible(identity, vector, identity(), 2, vector, source, source));
        assertFalse(compatible(identity, vector, null, 2, vector, source, source));
        assertFalse(compatible(identity, vector, identity, null, vector, source, source));
        assertFalse(compatible(identity, vector, identity, 3, vector, source, source));
        assertFalse(compatible(identity, vector, identity, 3,
                new float[]{1, 2, 3}, source, source));
        assertFalse(compatible(identity, vector, identity, 2, vector, null, source));
        assertFalse(compatible(identity, vector, identity, 2, vector, source,
                WikiEmbeddingIdentity.sourceHash("Source: Renamed\nSection: A\n\nsame body")));
    }

    @Test
    void zeroEmptyAndNonFiniteVectorsCannotBeCompared() {
        String identity = identity();
        String source = WikiEmbeddingIdentity.sourceHash("source");
        for (float[] invalid : new float[][]{null, {}, {0, 0}, {Float.NaN, 1},
                {1, Float.POSITIVE_INFINITY}, {Float.NEGATIVE_INFINITY, 1}}) {
            assertFalse(validVector(invalid));
            assertFalse(compatible(identity, invalid, identity, 2,
                    new float[]{1, 2}, source, source));
            assertFalse(compatible(identity, new float[]{1, 2}, identity, 2,
                    invalid, source, source));
        }
        assertTrue(validVector(new float[]{Float.MAX_VALUE, Float.MIN_VALUE}));
    }

    @Test
    void acceptedFiniteVectorsRetainCosineScoresWithoutFloatOverflowOrUnderflow() {
        float[] large = {Float.MAX_VALUE, Float.MAX_VALUE};
        float[] small = {Float.MIN_VALUE, 0};
        assertTrue(validVector(large));
        assertTrue(validVector(small));
        assertEquals(1f, WikiEmbeddingService.cosine(large, large), 0.00001f);
        assertEquals(1f, WikiEmbeddingService.cosine(small, small), 0.00001f);
    }

    @Test
    void providerInputVersionAndExactModelNameBelongToIdentity() {
        String original = WikiEmbeddingIdentity.of("local", "http://host/v1/", "Alias", 2, "v1", null);
        assertNotEquals(original, WikiEmbeddingIdentity.of("other", "http://host/v1", "Alias", 2, "v1", null));
        assertNotEquals(original, WikiEmbeddingIdentity.of("local", "http://host/v1", "alias", 2, "v1", null));
        assertNotEquals(original, WikiEmbeddingIdentity.of("local", "http://host/v1", "Alias", 2, "v2", null));
        assertNotEquals(original, WikiEmbeddingIdentity.of("local", "http://host/v1", "Alias", null, "v1", null));
        assertEquals(original, WikiEmbeddingIdentity.of("local", "http://HOST:80/v1", "Alias", 2, "v1", "generic"));
        assertThrows(IllegalArgumentException.class, () -> WikiEmbeddingIdentity.of(
                "local", "http://user:secret@host/v1", "Alias", 2, "v1", null));
    }

    @Test
    void malformedEndpointErrorsNeverEchoCredentialLikeUrlContents() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> WikiEmbeddingIdentity.normalizeEndpoint("http://host/v1?token=fixture-secret invalid"));
        assertFalse(failure.getMessage().contains("fixture-secret"));
        assertNull(failure.getCause(), "A raw URI parsing cause must not escape to existing exception loggers");
    }

    private String identity() {
        WikiEmbeddingService.Resolved resolved = service.resolveForKb(7L);
        assertNotNull(resolved);
        return resolved.identity();
    }

    private boolean validVector(float[] vector) {
        return WikiEmbeddingIdentity.validVector(vector);
    }

    private boolean compatible(String queryId, float[] query, String storedId, Integer dimensions,
                               float[] stored, String storedHash, String currentHash) {
        return WikiEmbeddingIdentity.compatible(queryId, query, storedId, dimensions, stored,
                storedHash, currentHash);
    }
}
