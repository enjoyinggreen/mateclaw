package vip.mate.wiki.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.test.util.ReflectionTestUtils;
import vip.mate.agent.AgentToolSet;
import vip.mate.agent.context.ChatOrigin;
import vip.mate.agent.model.AgentEntity;
import vip.mate.agent.repository.AgentMapper;
import vip.mate.agent.runtime.RuntimeToolSetResolver;
import vip.mate.auth.model.UserEntity;
import vip.mate.auth.repository.UserMapper;
import vip.mate.tool.guard.model.GuardDecision;
import vip.mate.tool.guard.model.GuardEvaluation;
import vip.mate.tool.guard.service.ToolGuardService;
import vip.mate.wiki.WikiProperties;
import vip.mate.wiki.dto.*;
import vip.mate.wiki.metrics.WikiMetrics;
import vip.mate.wiki.model.*;
import vip.mate.wiki.repository.WikiPageMapper;
import vip.mate.workspace.core.service.WorkspaceService;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WikiRetrievalServiceTest {
    private final WikiKnowledgeBaseService kbs = mock(WikiKnowledgeBaseService.class);
    private final AgentMapper agents = mock(AgentMapper.class);
    private final WorkspaceService workspaces = mock(WorkspaceService.class);
    private final UserMapper users = mock(UserMapper.class);
    private final WikiPageTypePermissionService permissions = mock(WikiPageTypePermissionService.class);
    private final RuntimeToolSetResolver tools = mock(RuntimeToolSetResolver.class);
    private final ToolGuardService guard = mock(ToolGuardService.class);
    private final WikiPageMapper mapper = mock(WikiPageMapper.class);
    private final WikiPageService pages = mock(WikiPageService.class);
    private final WikiChunkService chunks = mock(WikiChunkService.class);
    private final WikiEmbeddingService embeddings = mock(WikiEmbeddingService.class);
    private final WikiContentNormalizer normalizer = mock(WikiContentNormalizer.class);
    private final Map<Long, WikiPageEntity> corpus = new LinkedHashMap<>();
    private final Set<String> capabilities = Set.of("wiki_search_pages", "wiki_read_page", "wiki_semantic_search");
    private WikiInferenceAdmission inference;
    private WikiRetrievalDeadline deadlines;
    private WikiRetrievalService service;
    private HybridRetriever retriever;
    private AgentEntity agent;
    private WikiKnowledgeBaseEntity kb;
    private ChatOrigin origin;
    private final String identity = WikiEmbeddingIdentity.of("local", "http://localhost:8000/v1",
            "fixture-model", 2, "v1", "generic");
    private final String sourceHash = WikiEmbeddingIdentity.sourceHash("fixture-exact-source");

    @BeforeEach
    void setUp() {
        agent = new AgentEntity();
        agent.setId(3L);
        agent.setWorkspaceId(1L);
        agent.setEnabled(true);
        kb = new WikiKnowledgeBaseEntity();
        kb.setId(7L);
        kb.setWorkspaceId(1L);
        origin = ChatOrigin.web("conversation", "requester", 1L, null, null, 11L).withAgent(3L);
        UserEntity user = new UserEntity();
        user.setId(11L);
        user.setRole("user");
        when(users.selectById(11L)).thenReturn(user);
        when(agents.selectById(3L)).thenReturn(agent);
        when(workspaces.hasPermission(1L, 11L, "viewer")).thenReturn(true);
        when(kbs.getById(7L)).thenReturn(kb);
        when(kbs.listByAgentId(3L)).thenReturn(List.of(kb));
        when(permissions.resolve(3L, 7L)).thenReturn(new WikiPageTypePermissionService.Access(List.of(), false, false));
        when(tools.resolve(agent)).thenAnswer(invocation -> toolSet(capabilities));
        when(guard.evaluateToolCall(anyString(), anyString(), any(), anyString()))
                .thenAnswer(invocation -> GuardEvaluation.allow(invocation.getArgument(0)));
        when(mapper.selectCandidateHeaders(7L)).thenAnswer(invocation -> new ArrayList<>(corpus.values()));
        when(mapper.searchScopedFastIds(eq(7L), anyString(), anyList(), anyInt())).thenAnswer(invocation ->
                ((List<Long>) invocation.getArgument(2)).stream().filter(corpus::containsKey)
                        .limit((int) invocation.getArgument(3)).toList());
        when(mapper.searchScopedContentIds(eq(7L), anyString(), anyList(), anyList(), anyInt())).thenReturn(List.of());
        when(pages.getById(anyLong())).thenAnswer(invocation -> corpus.get(invocation.getArgument(0)));
        when(normalizer.extractImageRefs(anyString())).thenReturn(List.of());
        inference = new WikiInferenceAdmission();
        deadlines = new WikiRetrievalDeadline();
        retriever = new HybridRetriever(pages, chunks, embeddings, new WikiProperties(), mapper,
                mock(WikiMetrics.class), normalizer);
        service = new WikiRetrievalService(kbs, agents, workspaces, users, permissions, tools,
                guard, retriever, inference, deadlines);
        page(10L, "allowed", "concept");
    }

    @AfterEach
    void close() {
        service.close();
        inference.close();
        deadlines.close();
    }

    @Test
    void keywordOnlyInstallRetainsCitationIdentityAndDistinguishesCompletedNoMatch() {
        WikiRetrievalResult result = retrieve("keyword", 1000);
        assertNotNull(result);
        assertEquals("ready", result.status());
        assertEquals("7", result.pages().getFirst().kbId());
        assertEquals("allowed", result.pages().getFirst().slug());
        assertTrue(result.pages().getFirst().snippet().contains("search"));
        assertFalse(result.semanticApplied());
        corpus.clear();
        result = retrieve("keyword", 1000);
        assertEquals("no_match", result.status());
        assertTrue(result.pages().isEmpty());
    }

    @Test
    void unavailableEmbeddingsPreserveAuthorizedKeywordResultsWithoutClaimingNoMatch() {
        WikiRetrievalResult result = retrieve("hybrid", 1000);
        assertNotNull(result);
        assertEquals("degraded", result.status());
        assertFalse(result.semanticApplied());
        assertEquals("allowed", result.pages().getFirst().slug());
        assertTrue(result.degradedReasons().contains("embedding_unavailable"));
        corpus.clear();
        result = retrieve("hybrid", 1000);
        assertEquals("unavailable", result.status());
        assertTrue(result.pages().isEmpty());
    }

    @Test
    void forgedAgentOrWorkspaceOrNonMemberNeverDisclosesMetadata() {
        assertDenied(request(WikiRetrievalAccess.forAgent(origin, 99L, capabilities), "keyword", 1000));
        agent.setWorkspaceId(2L);
        assertDenied(request(access(), "keyword", 1000));
        agent.setWorkspaceId(1L);
        when(workspaces.hasPermission(1L, 11L, "viewer")).thenReturn(false);
        assertDenied(request(access(), "keyword", 1000));
        assertDenied(request(WikiRetrievalAccess.forPreview(1L, 99L), "keyword", 1000));
    }

    @Test
    void crossWorkspaceAndInvisibleKnowledgeBasesAreDeniedEvenWithCorrectAgent() {
        kb.setWorkspaceId(2L);
        assertDenied(request(access(), "keyword", 1000));
        kb.setWorkspaceId(1L);
        when(kbs.listByAgentId(3L)).thenReturn(List.of());
        assertDenied(request(access(), "keyword", 1000));
    }

    @Test
    void disabledWikiAndMissingReadOrSearchCapabilitySuppressAutomaticDisclosure() {
        agent.setWikiDisabled(true);
        WikiRetrievalResult disabled = service.retrieve(request(access(), "keyword", 1000));
        assertNotNull(disabled);
        assertEquals("disabled", disabled.status());
        agent.setWikiDisabled(false);
        when(tools.resolve(agent)).thenAnswer(invocation -> toolSet(Set.of("wiki_search_pages")));
        assertDenied(request(access(), "keyword", 1000));
        when(tools.resolve(agent)).thenAnswer(invocation -> toolSet(capabilities));
        assertDenied(request(WikiRetrievalAccess.forAgent(origin, 3L, Set.of("wiki_read_page")), "keyword", 1000));
        when(guard.evaluateToolCall(eq("wiki_read_page"), anyString(), any(), anyString()))
                .thenReturn(new GuardEvaluation("wiki_read_page", List.of(), null, GuardDecision.BLOCK, "denied"));
        assertDenied(request(access(), "keyword", 1000));
    }

    @Test
    void deniedHigherHitsDoNotCrowdOutLowerPermittedHitsOrLoadTheirExcerpts() {
        corpus.clear();
        WikiPageEntity denied = page(1L, "secret-title", "secret");
        WikiAgentPageTypePermissionEntity row = new WikiAgentPageTypePermissionEntity();
        row.setPageType("secret");
        row.setCanRead(0);
        when(permissions.resolve(3L, 7L))
                .thenReturn(new WikiPageTypePermissionService.Access(List.of(row), false, true));
        page(2L, "permitted-lower", "concept");
        WikiRetrievalResult result = service.retrieve(new WikiRetrievalRequest(access(), 7L, "search",
                "keyword", 1, System.nanoTime() + Duration.ofSeconds(1).toNanos()));
        assertNotNull(result);
        assertEquals("permitted-lower", result.pages().getFirst().slug());
        assertFalse(new ObjectMapper().valueToTree(result).toString().contains("secret-title"));
        verify(pages, never()).getById(denied.getId());
    }

    @Test
    void accessRevokedDuringExcerptConstructionIsRecheckedBeforeOutput() {
        AtomicBoolean revoked = new AtomicBoolean();
        when(permissions.resolve(3L, 7L)).thenAnswer(invocation ->
                new WikiPageTypePermissionService.Access(List.of(), revoked.get(), false));
        when(normalizer.extractImageRefs(anyString())).thenAnswer(invocation -> {
            revoked.set(true);
            return List.of();
        });
        WikiRetrievalResult result = retrieve("keyword", 1000);
        assertNotNull(result);
        assertTrue(result.pages().isEmpty());
        assertFalse(new ObjectMapper().valueToTree(result).toString().contains("allowed"));
    }

    @Test
    void revokedHigherHitDoesNotOccupyFinalTopKSlotAheadOfStillReadablePage() {
        corpus.clear();
        page(1L, "revoked-high", "transient");
        page(2L, "still-readable", "concept");
        AtomicBoolean revoked = new AtomicBoolean();
        when(permissions.resolve(3L, 7L)).thenAnswer(invocation -> {
            WikiAgentPageTypePermissionEntity row = new WikiAgentPageTypePermissionEntity();
            row.setPageType("transient");
            row.setCanRead(revoked.get() ? 0 : 1);
            return new WikiPageTypePermissionService.Access(List.of(row), false, true);
        });
        when(normalizer.extractImageRefs(contains("revoked-high"))).thenAnswer(invocation -> {
            revoked.set(true);
            return List.of();
        });
        WikiRetrievalResult result = service.retrieve(new WikiRetrievalRequest(access(), 7L, "search",
                "keyword", 1, System.nanoTime() + Duration.ofSeconds(1).toNanos()));
        assertEquals(List.of("still-readable"), result.pages().stream().map(WikiRetrievalResult.Page::slug).toList());
    }

    @Test
    void searchPolicyMustAllowTheActualKbNotJustAnUnspecifiedDiscoveryScope() {
        when(guard.evaluateToolCall(eq("wiki_search_pages"), anyString(), any(), anyString())).thenAnswer(invocation -> {
            String arguments = invocation.getArgument(1);
            return arguments.contains("\"kbIdParam\":\"7\"")
                    ? new GuardEvaluation("wiki_search_pages", List.of(), null, GuardDecision.BLOCK, "denied")
                    : GuardEvaluation.allow("wiki_search_pages");
        });
        WikiRetrievalResult result = service.retrieve(new WikiRetrievalRequest(access(), null, "search",
                "keyword", 5, System.nanoTime() + Duration.ofSeconds(1).toNanos()));
        assertEquals("denied", result.status());
        assertTrue(result.pages().isEmpty());
        verifyNoInteractions(mapper);
    }

    @Test
    void absoluteRequestBudgetCannotExtendTheFixedThreeSecondLimit() {
        CountDownLatch release = new CountDownLatch(1);
        when(mapper.selectCandidateHeaders(7L)).thenAnswer(invocation -> {
            awaitIgnoringInterrupts(release);
            return new ArrayList<>(corpus.values());
        });
        try {
            long start = System.nanoTime();
            WikiRetrievalResult result = retrieve("keyword", 30_000);
            long elapsedMillis = Duration.ofNanos(System.nanoTime() - start).toMillis();
            assertEquals("unavailable", result.status());
            assertTrue(result.pages().isEmpty());
            assertTrue(elapsedMillis < 3000, "Fixed limit exceeded: " + elapsedMillis);
        } finally {
            release.countDown();
        }
    }

    @Test
    void multipleKnowledgeBasesConsumeOneDeadlineIncludingAlreadyBuiltFallbackAndAccessWork() {
        WikiKnowledgeBaseEntity second = new WikiKnowledgeBaseEntity();
        second.setId(8L);
        second.setWorkspaceId(1L);
        when(kbs.listByAgentId(3L)).thenReturn(List.of(kb, second));
        when(kbs.getById(8L)).thenReturn(second);
        when(permissions.resolve(3L, 8L))
                .thenReturn(new WikiPageTypePermissionService.Access(List.of(), false, false));
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean secondStarted = new AtomicBoolean();
        when(mapper.selectCandidateHeaders(8L)).thenAnswer(invocation -> {
            secondStarted.set(true);
            awaitIgnoringInterrupts(release);
            return List.of();
        });
        try {
            long start = System.nanoTime();
            WikiRetrievalResult result = service.retrieve(new WikiRetrievalRequest(access(), null, "search",
                    "keyword", 5, System.nanoTime() + Duration.ofMillis(240).toNanos()));
            assertTrue(secondStarted.get());
            assertEquals("unavailable", result.status());
            assertTrue(result.pages().isEmpty(), "Fallback cannot be emitted without its final access recheck");
            assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 500);
        } finally {
            release.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"database", "filter", "excerpt"})
    void slowLocalStagesShareDeadlineAndCannotPublishLateResults(String stage) throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        try {
            if (stage.equals("database")) {
                when(mapper.selectCandidateHeaders(7L)).thenAnswer(invocation -> {
                    started.countDown();
                    awaitIgnoringInterrupts(release);
                    return new ArrayList<>(corpus.values());
                });
            } else if (stage.equals("filter")) {
                when(permissions.resolve(3L, 7L)).thenAnswer(invocation -> {
                    started.countDown();
                    awaitIgnoringInterrupts(release);
                    return new WikiPageTypePermissionService.Access(List.of(), false, false);
                });
            } else {
                when(normalizer.extractImageRefs(anyString())).thenAnswer(invocation -> {
                    started.countDown();
                    awaitIgnoringInterrupts(release);
                    return List.of();
                });
            }
            long start = System.nanoTime();
            WikiRetrievalResult result = retrieve("keyword", 160);
            assertNotNull(result);
            assertTrue(started.await(100, TimeUnit.MILLISECONDS));
            assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 700);
            assertEquals("unavailable", result.status());
            assertTrue(result.pages().isEmpty());
            assertTrue(result.degradedReasons().contains("timeout"));
            release.countDown();
            assertTrue(result.pages().isEmpty(), "Immutable response must not be updated by late work");
        } finally {
            release.countDown();
        }
    }

    @Test
    void expiredRequestsNeverStartWorkAndInvalidSearchInputsAreRejected() {
        WikiRetrievalResult result = retrieve("keyword", -1);
        assertNotNull(result);
        assertEquals("unavailable", result.status());
        verifyNoInteractions(mapper);
        assertThrows(IllegalArgumentException.class, () -> retrieve("invalid", 1000));
        assertThrows(IllegalArgumentException.class, () -> service.retrieve(new WikiRetrievalRequest(
                access(), 7L, "search", "keyword", 21, System.nanoTime() + 1_000_000_000L)));
    }

    @Test
    void compatibleSemanticPageIsRetrievedWithoutKeywordOverlap() {
        semanticModel();
        WikiPageEntity page = corpus.get(10L);
        vector(page);
        noKeywordMatches();
        WikiRetrievalResult result = retrieve("hybrid", 1500);
        assertNotNull(result);
        assertTrue(result.semanticApplied());
        assertEquals("ready", result.status());
        assertEquals("allowed", result.pages().getFirst().slug());
        assertTrue(result.pages().getFirst().matchedBy().contains("semantic"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"identity", "legacy", "dimensions", "source", "nonfinite"})
    void incompatibleVectorsNeverParticipateInSemanticRanking(String mismatch) {
        semanticModel();
        WikiPageEntity page = corpus.get(10L);
        vector(page);
        switch (mismatch) {
            case "identity" -> page.setEmbeddingIdentity(WikiEmbeddingIdentity.sourceHash("other-space"));
            case "legacy" -> page.setEmbeddingIdentity(null);
            case "dimensions" -> page.setEmbeddingDimensions(3);
            case "source" -> page.setEmbeddingSourceHash(WikiEmbeddingIdentity.sourceHash("old-input"));
            case "nonfinite" -> page.setEmbedding(WikiEmbeddingService.floatsToBytes(new float[]{Float.NaN, 1}));
        }
        noKeywordMatches();
        WikiRetrievalResult result = retrieve("hybrid", 1500);
        assertNotNull(result);
        assertFalse(result.semanticApplied());
        assertTrue(result.pages().isEmpty());
        assertEquals("unavailable", result.status());
        assertTrue(result.degradedReasons().contains("stale_index"));
    }

    @Test
    void orphanCrossKbAndDeniedPageChunksCannotContributeSemanticScoresOrMetadata() {
        semanticModel();
        noKeywordMatches();
        corpus.get(10L).setSourceRawIds("[42]");
        WikiPageEntity denied = page(11L, "denied-source-title", "secret");
        denied.setSourceRawIds("[99]");
        WikiAgentPageTypePermissionEntity row = new WikiAgentPageTypePermissionEntity();
        row.setPageType("secret");
        row.setCanRead(0);
        when(permissions.resolve(3L, 7L))
                .thenReturn(new WikiPageTypePermissionService.Access(List.of(row), false, true));
        WikiChunkEntity permitted = chunk(1L, 42L, 7L);
        WikiChunkEntity deniedChunk = chunk(2L, 99L, 7L);
        WikiChunkEntity orphan = chunk(3L, 123L, 7L);
        WikiChunkEntity crossKb = chunk(4L, 42L, 8L);
        when(chunks.listByKbId(7L)).thenReturn(List.of(permitted, deniedChunk, orphan, crossKb));
        when(embeddings.currentChunkSourceHash(permitted)).thenReturn(sourceHash);
        WikiRetrievalResult result = retrieve("semantic", 1500);
        assertNotNull(result);
        assertTrue(result.semanticApplied());
        assertEquals(List.of("allowed"), result.pages().stream().map(WikiRetrievalResult.Page::slug).toList());
        verify(embeddings, never()).currentChunkSourceHash(deniedChunk);
        verify(embeddings, never()).currentChunkSourceHash(orphan);
        verify(embeddings, never()).currentChunkSourceHash(crossKb);
        assertFalse(new ObjectMapper().valueToTree(result).toString().contains("denied-source-title"));
    }

    @Test
    void relationExpansionKeepsExistingRankingButExcludesDeniedNeighbors() {
        WikiPageEntity denied = page(11L, "denied-related-title", "secret");
        WikiPageEntity neighbor = page(12L, "allowed-related", "concept");
        WikiAgentPageTypePermissionEntity row = new WikiAgentPageTypePermissionEntity();
        row.setPageType("secret");
        row.setCanRead(0);
        when(permissions.resolve(3L, 7L))
                .thenReturn(new WikiPageTypePermissionService.Access(List.of(row), false, true));
        when(mapper.searchScopedFastIds(eq(7L), anyString(), anyList(), anyInt())).thenReturn(List.of(10L));
        WikiRelationService relations = mock(WikiRelationService.class);
        ReflectionTestUtils.setField(retriever, "relationService", relations);
        when(mapper.selectBatchLite(List.of(10L)))
                .thenReturn(List.of(new WikiPageLite(10L, "allowed", "allowed", null, "concept")));
        when(relations.relatedPages(7L, "allowed", 3)).thenReturn(List.of(
                new RelatedPageResult(denied.getSlug(), denied.getTitle(), null, 2, List.of("link")),
                new RelatedPageResult(neighbor.getSlug(), neighbor.getTitle(), null, 1, List.of("link"))));
        when(pages.getBySlug(7L, denied.getSlug())).thenReturn(denied);
        when(pages.getBySlug(7L, neighbor.getSlug())).thenReturn(neighbor);
        WikiRetrievalResult result = retrieve("keyword", 1500);
        assertNotNull(result);
        assertEquals(List.of("allowed", "allowed-related"),
                result.pages().stream().map(WikiRetrievalResult.Page::slug).toList());
        assertFalse(new ObjectMapper().valueToTree(result).toString().contains("denied-related-title"));
    }

    @Test
    void higherScoringPermittedRelationCandidateCompetesBeforeFinalTopKAndExcerpts() {
        semanticModel();
        vector(corpus.get(10L));
        WikiPageEntity neighbor = page(12L, "boosted-neighbor", "concept");
        when(mapper.searchScopedFastIds(eq(7L), anyString(), anyList(), anyInt())).thenReturn(List.of(10L));
        WikiRelationService relations = mock(WikiRelationService.class);
        ReflectionTestUtils.setField(retriever, "relationService", relations);
        when(mapper.selectBatchLite(List.of(10L)))
                .thenReturn(List.of(new WikiPageLite(10L, "allowed", "allowed", null, "concept")));
        when(relations.relatedPages(7L, "allowed", 3)).thenReturn(List.of(
                new RelatedPageResult(neighbor.getSlug(), neighbor.getTitle(), null, 1, List.of("link"))));
        when(pages.getBySlug(7L, neighbor.getSlug())).thenReturn(neighbor);
        WikiRetrievalResult result = service.retrieve(new WikiRetrievalRequest(access(), 7L, "search",
                "hybrid", 1, System.nanoTime() + Duration.ofSeconds(1).toNanos()));
        assertTrue(result.semanticApplied());
        assertEquals(List.of("boosted-neighbor"), result.pages().stream().map(WikiRetrievalResult.Page::slug).toList());
        assertTrue(result.pages().getFirst().matchedBy().contains("relation_boost"));
    }

    @Test
    void silentInferenceUsesAtMost1800msAndReturnsCompletedKeywordFallback() {
        EmbeddingModel model = semanticModel();
        CountDownLatch release = new CountDownLatch(1);
        when(model.embed("search")).thenAnswer(invocation -> {
            awaitIgnoringInterrupts(release);
            return new float[]{1, 0};
        });
        try {
            long start = System.nanoTime();
            WikiRetrievalResult result = retrieve("hybrid", 2500);
            assertNotNull(result);
            assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 2300);
            assertEquals("degraded", result.status());
            assertEquals("allowed", result.pages().getFirst().slug());
            assertTrue(result.degradedReasons().contains("embedding_timeout"));
            assertFalse(result.semanticApplied());
        } finally {
            release.countDown();
        }
    }

    @Test
    void retrievalSaturationRejectsWithoutGrowingWorkersOrWaitingForBlockedDrivers() throws Exception {
        CountDownLatch started = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        when(mapper.selectCandidateHeaders(7L)).thenAnswer(invocation -> {
            started.countDown();
            awaitIgnoringInterrupts(release);
            return new ArrayList<>(corpus.values());
        });
        ExecutorService callers = Executors.newFixedThreadPool(4);
        try {
            List<Future<WikiRetrievalResult>> pending = new ArrayList<>();
            for (int i = 0; i < 4; i++) pending.add(callers.submit(() -> retrieve("keyword", 2000)));
            assertTrue(started.await(1, TimeUnit.SECONDS));
            long start = System.nanoTime();
            WikiRetrievalResult result = retrieve("keyword", 2000);
            assertNotNull(result);
            assertEquals(List.of("overloaded"), result.degradedReasons());
            assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 500);
            release.countDown();
            for (Future<WikiRetrievalResult> future : pending) future.get(1, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            callers.shutdownNow();
        }
    }

    @Test
    void jdbcRemainingDeadlineSetsStatementTimeoutAndCancelsTheRunningStatement() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        AtomicInteger timeoutSeconds = new AtomicInteger();
        DataSource real = new DriverManagerDataSource("jdbc:h2:mem:wiki_retrieval_deadline", "sa", "");
        try (Connection connection = real.getConnection()) {
            Connection tracked = spy(connection);
            doAnswer(invocation -> {
                PreparedStatement statement = spy(connection.prepareStatement(invocation.getArgument(0)));
                doAnswer(setter -> {
                    timeoutSeconds.set(setter.getArgument(0));
                    return setter.callRealMethod();
                }).when(statement).setQueryTimeout(anyInt());
                doAnswer(execute -> {
                    awaitIgnoringInterrupts(release);
                    return execute.callRealMethod();
                }).when(statement).execute();
                doAnswer(cancel -> {
                    cancelled.countDown();
                    release.countDown();
                    return null;
                }).when(statement).cancel();
                return statement;
            }).when(tracked).prepareStatement(anyString());
            DataSource source = mock(DataSource.class);
            when(source.getConnection()).thenReturn(tracked);
            Configuration configuration = new Configuration(new Environment("deadline",
                    new JdbcTransactionFactory(), source));
            configuration.addInterceptor(deadlines);
            configuration.addMapper(DeadlineMapper.class);
            var sessions = new SqlSessionFactoryBuilder().build(configuration);
            when(mapper.selectCandidateHeaders(7L)).thenAnswer(invocation -> {
                try (var session = sessions.openSession()) {
                    session.getMapper(DeadlineMapper.class).one();
                    return new ArrayList<>(corpus.values());
                } finally {
                    finished.countDown();
                }
            });
            try {
                WikiRetrievalResult result = retrieve("keyword", 200);
                assertEquals("unavailable", result.status());
                assertEquals(1, timeoutSeconds.get(), "Remaining 170ms must reach the JDBC statement");
                assertTrue(cancelled.await(1, TimeUnit.SECONDS));
            } finally {
                release.countDown();
                assertTrue(finished.await(1, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void diagnosticsIdentifyAuthorizedStageAndKbWithoutRawProviderOrDeniedMetadata() {
        Logger logger = (Logger) LoggerFactory.getLogger(WikiRetrievalService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        when(mapper.selectCandidateHeaders(7L)).thenThrow(
                new IllegalStateException("fixture-secret-upstream-body-denied-page-title"));
        try {
            WikiRetrievalResult result = retrieve("keyword", 1000);
            assertEquals("unavailable", result.status());
            String logs = appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .reduce("", (a, b) -> a + "\n" + b);
            assertTrue(logs.contains("stage=keyword_candidates"));
            assertTrue(logs.contains("kbId=7"));
            assertTrue(logs.contains("cause=local_failure"));
            assertFalse(logs.contains("fixture-secret"));
            assertFalse(logs.contains("denied-page-title"));
            assertFalse(new ObjectMapper().valueToTree(result).toString().contains("fixture-secret"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    interface DeadlineMapper {
        @Select("SELECT 1")
        Integer one();
    }

    @Test
    void actualSqlAppliesWorkspaceKbAndAuthorizedIdsBeforeSearchLimit() throws Exception {
        DataSource source = new DriverManagerDataSource("jdbc:h2:mem:wiki_retrieval_scope", "sa", "");
        try (Connection connection = source.getConnection()) {
            connection.createStatement().execute("CREATE TABLE mate_wiki_page (id BIGINT, kb_id BIGINT, slug VARCHAR, " +
                    "page_type VARCHAR, source_raw_ids VARCHAR, title VARCHAR, summary VARCHAR, content VARCHAR, " +
                    "deleted INT, archived INT)");
            connection.createStatement().execute("INSERT INTO mate_wiki_page VALUES " +
                    "(1,7,'denied','secret',NULL,'needle','needle','needle',0,0)," +
                    "(2,7,'allowed','concept',NULL,'needle','needle','needle',0,0)," +
                    "(3,8,'foreign','concept',NULL,'needle','needle','needle',0,0)");
            Configuration configuration = new Configuration(new Environment("scope", new JdbcTransactionFactory(), source));
            configuration.setMapUnderscoreToCamelCase(true);
            configuration.addInterceptor(deadlines);
            configuration.addMapper(WikiPageMapper.class);
            try (var session = new SqlSessionFactoryBuilder().build(configuration).openSession();
                 var binding = deadlines.bind(deadlines.start(System.nanoTime() + Duration.ofSeconds(1).toNanos()))) {
                WikiPageMapper actual = session.getMapper(WikiPageMapper.class);
                assertEquals(List.of(1L, 2L), actual.selectCandidateHeaders(7L).stream().map(WikiPageEntity::getId).toList());
                assertEquals(List.of(2L), actual.searchScopedFastIds(7L, "%needle%", List.of(2L), 1));
                assertEquals(List.of(2L), actual.searchScopedContentIds(7L, "%needle%", List.of(2L), List.of(), 1));
                assertTrue(actual.searchScopedFastIds(7L, "%needle%", List.of(3L), 1).isEmpty());
                assertTrue(actual.searchScopedContentIds(7L, "%needle%", List.of(2L), List.of(2L), 1).isEmpty());
            }
        }
    }

    private void noKeywordMatches() {
        when(mapper.searchScopedFastIds(eq(7L), anyString(), anyList(), anyInt())).thenReturn(List.of());
    }

    private EmbeddingModel semanticModel() {
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed("search")).thenReturn(new float[]{1, 0});
        when(embeddings.resolveForKb(7L))
                .thenReturn(new WikiEmbeddingService.Resolved(model, "fixture-model", 9L, identity, "local"));
        when(embeddings.currentPageSourceHash(any())).thenReturn(sourceHash);
        when(chunks.listByKbId(7L)).thenReturn(List.of());
        return model;
    }

    private void vector(WikiPageEntity page) {
        page.setEmbedding(WikiEmbeddingService.floatsToBytes(new float[]{1, 0}));
        page.setEmbeddingIdentity(identity);
        page.setEmbeddingDimensions(2);
        page.setEmbeddingSourceHash(sourceHash);
    }

    private WikiChunkEntity chunk(Long id, Long rawId, Long kbId) {
        WikiChunkEntity chunk = new WikiChunkEntity();
        chunk.setId(id);
        chunk.setRawId(rawId);
        chunk.setKbId(kbId);
        chunk.setContent("chunk-content");
        chunk.setEmbedding(WikiEmbeddingService.floatsToBytes(new float[]{1, 0}));
        chunk.setEmbeddingIdentity(identity);
        chunk.setEmbeddingDimensions(2);
        chunk.setEmbeddingSourceHash(sourceHash);
        return chunk;
    }

    private WikiRetrievalAccess access() {
        return WikiRetrievalAccess.forAgent(origin, 3L, capabilities);
    }

    private WikiRetrievalRequest request(WikiRetrievalAccess access, String mode, long millis) {
        return new WikiRetrievalRequest(access, 7L, "search", mode, 5,
                System.nanoTime() + Duration.ofMillis(millis).toNanos());
    }

    private WikiRetrievalResult retrieve(String mode, long millis) {
        return service.retrieve(request(access(), mode, millis));
    }

    private void assertDenied(WikiRetrievalRequest request) {
        WikiRetrievalResult result = service.retrieve(request);
        assertNotNull(result);
        assertEquals("denied", result.status());
        assertTrue(result.pages().isEmpty());
    }

    private WikiPageEntity page(long id, String slug, String type) {
        WikiPageEntity page = new WikiPageEntity();
        page.setId(id);
        page.setKbId(7L);
        page.setSlug(slug);
        page.setTitle(slug);
        page.setPageType(type);
        page.setContent("A search excerpt for " + slug);
        corpus.put(id, page);
        return page;
    }

    private static AgentToolSet toolSet(Set<String> names) {
        List<ToolCallback> callbacks = names.stream().map(name -> {
            ToolCallback callback = mock(ToolCallback.class);
            ToolDefinition definition = mock(ToolDefinition.class);
            when(definition.name()).thenReturn(name);
            when(callback.getToolDefinition()).thenReturn(definition);
            return callback;
        }).toList();
        return AgentToolSet.fromCallbacks(List.of(), callbacks);
    }

    private static void awaitIgnoringInterrupts(CountDownLatch latch) {
        boolean released = false;
        while (!released) {
            try {
                latch.await();
                released = true;
            } catch (InterruptedException ignored) {
                // Simulate a driver/transport that ignores client cancellation.
            }
        }
    }
}
