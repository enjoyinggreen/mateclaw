package vip.mate.wiki.service;

import cn.hutool.json.JSONUtil;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import vip.mate.agent.model.AgentEntity;
import vip.mate.agent.repository.AgentMapper;
import vip.mate.agent.runtime.RuntimeToolSetResolver;
import vip.mate.auth.repository.UserMapper;
import vip.mate.tool.guard.service.ToolGuardService;
import vip.mate.tool.guard.model.GuardDecision;
import vip.mate.wiki.dto.WikiRetrievalRequest;
import vip.mate.wiki.dto.WikiRetrievalResult;
import vip.mate.wiki.model.WikiKnowledgeBaseEntity;
import vip.mate.wiki.model.WikiPageEntity;
import vip.mate.workspace.core.service.WorkspaceService;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

@Slf4j
@Service
public class WikiRetrievalService implements AutoCloseable {
    private static final long TOTAL_NANOS = Duration.ofMillis(3000).toNanos();
    private static final long FINALIZATION_NANOS = Duration.ofMillis(30).toNanos();
    private static final long SEMANTIC_NANOS = Duration.ofMillis(1800).toNanos();
    private static final long FALLBACK_FINALIZATION_NANOS = Duration.ofMillis(120).toNanos();
    private final WikiKnowledgeBaseService kbs;
    private final AgentMapper agents;
    private final WorkspaceService workspaces;
    private final UserMapper users;
    private final WikiPageTypePermissionService permissions;
    private final RuntimeToolSetResolver tools;
    private final ToolGuardService guard;
    private final HybridRetriever retriever;
    private final WikiInferenceAdmission inference;
    private final WikiRetrievalDeadline deadlines;
    private final ThreadPoolExecutor workers = boundedWorkers(4, "wiki-retrieval-");
    private final ThreadPoolExecutor semanticWorkers = boundedWorkers(2, "wiki-semantic-");

    public WikiRetrievalService(WikiKnowledgeBaseService kbs, AgentMapper agents, WorkspaceService workspaces,
                                UserMapper users, WikiPageTypePermissionService permissions,
                                @Lazy RuntimeToolSetResolver tools, ToolGuardService guard, HybridRetriever retriever,
                                WikiInferenceAdmission inference, WikiRetrievalDeadline deadlines) {
        this.kbs = kbs;
        this.agents = agents;
        this.workspaces = workspaces;
        this.users = users;
        this.permissions = permissions;
        this.tools = tools;
        this.guard = guard;
        this.retriever = retriever;
        this.inference = inference;
        this.deadlines = deadlines;
    }

    public WikiRetrievalResult retrieve(WikiRetrievalRequest request) {
        Objects.requireNonNull(request);
        if (request.topK() < 1 || request.topK() > 20 || request.mode() == null
                || !Set.of("keyword", "semantic", "hybrid").contains(request.mode())) {
            throw new IllegalArgumentException("Invalid retrieval mode or topK");
        }
        long start = System.nanoTime();
        long remaining = Math.min(TOTAL_NANOS, request.deadlineNanos() - start) - FINALIZATION_NANOS;
        if (remaining <= 0) return empty("unavailable", "timeout");
        WikiRetrievalDeadline.Scope scope = deadlines.start(start + remaining);
        FutureTask<WikiRetrievalResult> task = new FutureTask<>(() -> {
            try (var binding = deadlines.bind(scope)) {
                return retrieveWithin(request, scope);
            }
        });
        try {
            workers.execute(task);
        } catch (RejectedExecutionException e) {
            diagnostic("admission", "overloaded", "worker_capacity", null);
            return empty("unavailable", "overloaded");
        }
        try {
            WikiRetrievalResult result = task.get(Math.max(1, scope.remainingNanos()), TimeUnit.NANOSECONDS);
            scope.check();
            return result;
        } catch (TimeoutException | WikiRetrievalDeadline.Expired e) {
            scope.cancel();
            task.cancel(true);
            diagnostic(scope.stage(), "timeout", "deadline", scope.kbId());
            return empty("unavailable", "timeout");
        } catch (InterruptedException e) {
            scope.cancel();
            task.cancel(true);
            Thread.currentThread().interrupt();
            return empty("unavailable", "cancelled");
        } catch (ExecutionException e) {
            scope.cancel();
            if (e.getCause() instanceof AccessFailure denied) return empty(denied.status, denied.status);
            if (e.getCause() instanceof WikiRetrievalDeadline.Expired) {
                diagnostic(scope.stage(), "timeout", "deadline", scope.kbId());
                return empty("unavailable", "timeout");
            }
            diagnostic(scope.stage(), "unavailable", "local_failure", scope.kbId());
            return empty("unavailable", "unavailable");
        }
    }

    private WikiRetrievalResult retrieveWithin(WikiRetrievalRequest request, WikiRetrievalDeadline.Scope scope) {
        scope.check();
        WikiRetrievalAccess access = request.access();
        requireActor(access, request, scope);
        List<WikiKnowledgeBaseEntity> visible = access.preview
                ? (request.kbId() == null ? List.of() : List.of(requireKb(access, request.kbId(), scope)))
                : kbs.listByAgentId(access.requestedAgentId);
        scope.check();
        List<WikiKnowledgeBaseEntity> selected = visible.stream()
                .filter(kb -> Objects.equals(kb.getWorkspaceId(), access.workspaceId))
                .filter(kb -> request.kbId() == null || request.kbId().equals(kb.getId()))
                .sorted(Comparator.comparing(WikiKnowledgeBaseEntity::getId)).toList();
        if (request.kbId() != null && selected.isEmpty()) throw new AccessFailure("denied");
        List<Prepared> prepared = new ArrayList<>();
        Set<String> accessReasons = new LinkedHashSet<>();
        for (WikiKnowledgeBaseEntity kb : selected) {
            scope.check();
            requireKb(access, kb.getId(), scope);
            scope.stage("access", kb.getId());
            if (!access.preview && !toolAllowed(access, "wiki_search_pages", request, kb.getId(), null)) {
                accessReasons.add("denied");
                continue;
            }
            WikiPageTypePermissionService.Access pageAccess = permissions.resolve(access.requestedAgentId, kb.getId());
            scope.check();
            Predicate<WikiPageEntity> allowed = page -> readable(access, request, kb.getId(), page, pageAccess, scope);
            HybridRetriever.ScopedSearch search = retriever.scopedKeyword(kb.getId(), request.query(),
                    scope, allowed);
            List<HybridRetriever.ScopedHit> hits = retriever.scopedResults(search, request.topK(), scope,
                    page -> readableNow(access, request, kb.getId(), page, scope));
            prepared.add(new Prepared(kb, search, hits, pageAccess));
        }
        if (prepared.isEmpty() && !accessReasons.isEmpty()) return empty("denied", "denied");
        SemanticBatch semantic = semantic(request, prepared, scope);
        List<WikiRetrievalResult.Page> output = new ArrayList<>();
        for (Prepared plan : prepared) {
            WikiKnowledgeBaseEntity kb = plan.kb();
            HybridRetriever.ScopedSemantic applied = semantic.results().get(kb.getId());
            List<HybridRetriever.ScopedHit> hits = applied == null ? plan.fallback()
                    : retriever.scopedResults(applied.search(), request.topK(), scope,
                    page -> readableNow(access, request, kb.getId(), page, scope));
            for (HybridRetriever.ScopedHit hit : hits) {
                requireActor(access, request, scope);
                requireKb(access, kb.getId(), scope);
                if (!access.preview && !toolAllowed(access, "wiki_search_pages", request, kb.getId(), null)) {
                    accessReasons.add("denied");
                    continue;
                }
                if (!access.preview && kbs.listByAgentId(access.requestedAgentId).stream()
                        .noneMatch(current -> kb.getId().equals(current.getId()))) continue;
                WikiPageTypePermissionService.Access current = permissions.resolve(access.requestedAgentId, kb.getId());
                WikiPageEntity page = retriever.scopedPage(hit.pageId());
                if (!readable(access, request, kb.getId(), page, current, scope)) continue;
                var result = hit.result();
                output.add(new WikiRetrievalResult.Page(kb.getId().toString(), result.slug(), result.title(),
                        result.summary(), result.snippet(), result.matchedBy(), result.reason(),
                        result.score(), result.imageRefs()));
                scope.check();
            }
        }
        output.sort(Comparator.comparingDouble(WikiRetrievalResult.Page::score).reversed()
                .thenComparing(WikiRetrievalResult.Page::kbId).thenComparing(WikiRetrievalResult.Page::slug));
        List<WikiRetrievalResult.Page> top = output.stream().limit(request.topK()).toList();
        Set<String> reasons = new LinkedHashSet<>(semantic.reasons());
        reasons.addAll(accessReasons);
        boolean degraded = !reasons.isEmpty();
        boolean semanticApplied = semantic.results().values().stream().anyMatch(HybridRetriever.ScopedSemantic::applied);
        scope.check();
        return new WikiRetrievalResult(top, top.isEmpty() && accessReasons.contains("denied") ? "denied"
                : degraded ? (top.isEmpty() ? "unavailable" : "degraded")
                : (top.isEmpty() ? "no_match" : "ready"), semanticApplied ? request.mode() : "keyword",
                semanticApplied, List.copyOf(reasons), false);
    }

    private SemanticBatch semantic(WikiRetrievalRequest request, List<Prepared> plans,
                                    WikiRetrievalDeadline.Scope parent) {
        if ("keyword".equals(request.mode())) return new SemanticBatch(Map.of(), Set.of());
        long budget = Math.min(SEMANTIC_NANOS, parent.remainingNanos() - FALLBACK_FINALIZATION_NANOS);
        if (budget <= 0) return new SemanticBatch(Map.of(), Set.of("embedding_timeout"));
        long deadlineNanos = System.nanoTime() + budget;
        WikiRetrievalDeadline.Scope scope = deadlines.start(deadlineNanos);
        FutureTask<SemanticBatch> task = new FutureTask<>(() -> {
            try (var binding = deadlines.bind(scope)) {
            Map<Long, HybridRetriever.ScopedSemantic> results = new LinkedHashMap<>();
            Set<String> reasons = new LinkedHashSet<>();
            for (Prepared plan : plans) {
                scope.check();
                scope.stage("embedding", plan.kb().getId());
                var resolved = retriever.scopedEmbedding(plan.kb().getId());
                scope.check();
                if (resolved == null || resolved.providerId() == null || resolved.identity() == null) {
                    reasons.add("embedding_unavailable");
                    diagnostic("embedding", "unavailable", "model_not_configured", plan.kb().getId());
                    continue;
                }
                var outcome = inference.call(resolved.providerId(), deadlineNanos,
                        () -> resolved.model().embed(request.query()));
                if (outcome.status() != WikiInferenceAdmission.Status.READY) {
                    String code = switch (outcome.status()) {
                        case TIMEOUT, CANCELLED -> "embedding_timeout";
                        case BUSY -> "embedding_busy";
                        default -> "embedding_unavailable";
                    };
                    reasons.add(code);
                    diagnostic("embedding", code, "inference_" + outcome.status().name().toLowerCase(Locale.ROOT),
                            plan.kb().getId());
                    continue;
                }
                if (!WikiEmbeddingIdentity.validVector(outcome.value())) {
                    reasons.add("embedding_invalid_response");
                    diagnostic("embedding", "invalid_response", "invalid_vector", plan.kb().getId());
                    continue;
                }
                var ranked = retriever.scopedSemantic(plan.search(), outcome.value(), resolved.identity(), request.mode(),
                        scope, page -> readable(request.access(), request, plan.kb().getId(), page, plan.pageAccess(), scope));
                results.put(plan.kb().getId(), ranked);
                if (ranked.stale()) reasons.add("stale_index");
            }
            scope.check();
            return new SemanticBatch(Map.copyOf(results), Set.copyOf(reasons));
            }
        });
        try {
            semanticWorkers.execute(task);
            return task.get(Math.max(1, scope.remainingNanos()), TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException e) {
            return new SemanticBatch(Map.of(), Set.of("embedding_busy"));
        } catch (InterruptedException e) {
            scope.cancel();
            task.cancel(true);
            Thread.currentThread().interrupt();
            throw new WikiRetrievalDeadline.Expired();
        } catch (TimeoutException | ExecutionException e) {
            scope.cancel();
            task.cancel(true);
            String code = e instanceof TimeoutException
                    || e.getCause() instanceof WikiRetrievalDeadline.Expired ? "embedding_timeout" : "embedding_unavailable";
            diagnostic(scope.stage(), code, "stage_incomplete", scope.kbId());
            return new SemanticBatch(Map.of(), Set.of(code));
        }
    }

    private record Prepared(WikiKnowledgeBaseEntity kb, HybridRetriever.ScopedSearch search,
                            List<HybridRetriever.ScopedHit> fallback, WikiPageTypePermissionService.Access pageAccess) {}
    private record SemanticBatch(Map<Long, HybridRetriever.ScopedSemantic> results, Set<String> reasons) {}

    private void requireActor(WikiRetrievalAccess access, WikiRetrievalRequest request,
                              WikiRetrievalDeadline.Scope scope) {
        scope.check();
        if (access == null || access.workspaceId == null) throw new AccessFailure("denied");
        if (access.userId != null) {
            var user = users.selectById(access.userId);
            if (user == null || (!"admin".equalsIgnoreCase(user.getRole())
                    && !workspaces.hasPermission(access.workspaceId, access.userId, "viewer"))) {
                throw new AccessFailure("denied");
            }
        } else if (access.preview || access.origin == null
                || (access.origin.channelId() == null && !access.origin.cronOrigin())) {
            throw new AccessFailure("denied");
        }
        scope.check();
        if (access.preview) return;
        if (access.origin == null || access.requestedAgentId == null
                || !access.requestedAgentId.equals(access.origin.agentId())) throw new AccessFailure("denied");
        AgentEntity agent = agents.selectById(access.requestedAgentId);
        if (agent == null || !access.workspaceId.equals(agent.getWorkspaceId())
                || Boolean.FALSE.equals(agent.getEnabled())) throw new AccessFailure("denied");
        if (Boolean.TRUE.equals(agent.getWikiDisabled())) throw new AccessFailure("disabled");
        if (Boolean.TRUE.equals(agent.getToolsDisabled())) throw new AccessFailure("denied");
        Set<String> effective = tools.resolve(agent).callbackByName().keySet();
        for (String tool : List.of("wiki_search_pages", "wiki_read_page")) {
            if (!effective.contains(tool) || (access.allowedTools != null && !access.allowedTools.contains(tool))
                    || !toolAllowed(access, tool, request, request.kbId(), null)) throw new AccessFailure("denied");
            scope.check();
        }
    }

    private WikiKnowledgeBaseEntity requireKb(WikiRetrievalAccess access, Long kbId,
                                               WikiRetrievalDeadline.Scope scope) {
        scope.check();
        WikiKnowledgeBaseEntity kb = kbs.getById(kbId);
        scope.check();
        if (kb == null || !access.workspaceId.equals(kb.getWorkspaceId())) throw new AccessFailure("denied");
        return kb;
    }

    private boolean readable(WikiRetrievalAccess access, WikiRetrievalRequest request, Long kbId,
                             WikiPageEntity page, WikiPageTypePermissionService.Access pageAccess,
                             WikiRetrievalDeadline.Scope scope) {
        scope.check();
        boolean result = page != null && kbId.equals(page.getKbId()) && !"system".equals(page.getPageType())
                && !Integer.valueOf(1).equals(page.getArchived()) && !Integer.valueOf(1).equals(page.getDeleted())
                && pageAccess.canRead(page.getPageType())
                && (access.preview || toolAllowed(access, "wiki_read_page", request, kbId, page.getSlug()));
        scope.check();
        return result;
    }

    private boolean readableNow(WikiRetrievalAccess access, WikiRetrievalRequest request, Long kbId,
                                WikiPageEntity page, WikiRetrievalDeadline.Scope scope) {
        scope.check();
        return readable(access, request, kbId, page, permissions.resolve(access.requestedAgentId, kbId), scope);
    }

    private boolean toolAllowed(WikiRetrievalAccess access, String tool, WikiRetrievalRequest request,
                                Long kbId, String slug) {
        String arguments = JSONUtil.createObj().set("agentId", String.valueOf(access.requestedAgentId))
                .set("kbIdParam", kbId == null ? null : kbId.toString())
                .set("query", request.query()).set("slug", slug).toString();
        return guard.evaluateToolCall(tool, arguments, access.origin.conversationId(),
                access.requestedAgentId.toString()).decision() == GuardDecision.ALLOW;
    }

    private static WikiRetrievalResult empty(String status, String reason) {
        return new WikiRetrievalResult(List.of(), status, "keyword", false, List.of(reason), false);
    }

    private static void diagnostic(String stage, String code, String cause, Long kbId) {
        log.warn("[WikiRetrieval] stage={} code={} cause={} kbId={}", stage, code, cause, kbId);
    }

    private static ThreadPoolExecutor boundedWorkers(int count, String prefix) {
        AtomicInteger sequence = new AtomicInteger();
        return new ThreadPoolExecutor(count, count, 0, TimeUnit.MILLISECONDS, new SynchronousQueue<>(), task -> {
            Thread thread = new Thread(task, prefix + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    private static final class AccessFailure extends RuntimeException {
        private final String status;

        AccessFailure(String status) {
            super(status, null, false, false);
            this.status = status;
        }
    }

    @Override
    @PreDestroy
    public void close() {
        workers.shutdownNow();
        semanticWorkers.shutdownNow();
    }
}
