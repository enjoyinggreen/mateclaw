package vip.mate.llm.chatmodel;

import com.microsoft.copilot.CopilotClient;
import com.microsoft.copilot.CopilotSession;
import com.microsoft.copilot.rpc.CopilotClientOptions;
import com.microsoft.copilot.rpc.CopilotClientMode;
import com.microsoft.copilot.rpc.GitHubTokenProviderResult;
import com.microsoft.copilot.generated.rpc.Model;
import com.microsoft.copilot.rpc.PermissionRequestResult;
import com.microsoft.copilot.rpc.CreateSessionOptions;
import com.microsoft.copilot.rpc.ToolDefinition;
import com.microsoft.copilot.rpc.RuntimeConnection;
import com.microsoft.copilot.rpc.ClientGitHubOptions;
import com.microsoft.copilot.rpc.ClientModelOptions;
import com.microsoft.copilot.rpc.SessionEventOptions;
import com.microsoft.copilot.rpc.SessionGitHubOptions;
import com.microsoft.copilot.rpc.SessionPermissionOptions;
import com.microsoft.copilot.rpc.SessionSkillOptions;
import com.microsoft.copilot.rpc.SessionStateOptions;
import com.microsoft.copilot.rpc.SessionToolOptions;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import vip.mate.llm.copilot.CopilotDiagnosticRecorder;
import vip.mate.llm.copilot.CopilotProperties;
import vip.mate.llm.copilot.CopilotRequestHandlerAdapter;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.List;
import java.util.Map;

@Component
public class CopilotRuntimeManager {

    private static final long TOKEN_LIFETIME_SECONDS = 86_400L;

    private final CopilotProperties properties;
    private final CopilotClient client;
    private final Map<Long, AgentSessionState> agentSessions = new ConcurrentHashMap<>();

    @Autowired
    public CopilotRuntimeManager(
            CopilotProperties properties, CopilotDiagnosticRecorder diagnosticRecorder) {
        this(
                properties,
                new CopilotClient(clientOptions(properties, diagnosticRecorder)));
    }

    CopilotRuntimeManager(CopilotProperties properties, CopilotClient client) {
        this.properties = properties;
        this.client = client;
    }

    static CopilotClientOptions clientOptions(
            CopilotProperties properties, CopilotDiagnosticRecorder diagnosticRecorder) {
        CopilotClientOptions options =
                new CopilotClientOptions()
                        .setMode(CopilotClientMode.EMPTY)
                        .setRuntime(RuntimeConnection.forDefault()
                                .setBaseDirectory(Path.of("data", "copilot-runtime").toAbsolutePath().normalize().toString()))
                        .setGitHub(new ClientGitHubOptions().setUseLoggedInUser(false));
        String token = configuredToken(properties);
        if (token != null) {
            options.getGitHub().setToken(token);
        }
        if (properties.getDiagnostics().isEnabled()) {
            options.setModels(new ClientModelOptions()
                    .setRequestHandler(new CopilotRequestHandlerAdapter(diagnosticRecorder)));
        }
        return options;
    }

    @PostConstruct
    public void start() {
        if (hasUsableCredential()) {
            client.start().join();
        }
    }

    public boolean hasUsableCredential() {
        return configuredToken() != null;
    }

    public CompletableFuture<CopilotSession> createSession(CreateSessionOptions config) {
        if (!hasUsableCredential()) {
            throw new IllegalStateException("Copilot runtime credential is not configured");
        }
        SessionToolOptions tools = config.getTools() == null ? new SessionToolOptions() : config.getTools();
        tools.setAvailableTools(tools.getDefinitions() == null
                ? List.of() : tools.getDefinitions().stream().map(ToolDefinition::name).toList());
        SessionEventOptions events = config.getEvents() == null ? new SessionEventOptions() : config.getEvents();
        events.setIncludeSubAgentStreamingEvents(false);
        config.setTools(tools)
                .setState(new SessionStateOptions().setEnableCrossSessionStore(false))
                .setEnableConfigDiscovery(false)
                .setSkills(new SessionSkillOptions().setEnabled(false))
                .setEvents(events)
                .setPermissions(new SessionPermissionOptions().setOnRequest((request, invocation) ->
                        CompletableFuture.completedFuture(PermissionRequestResult.reject(
                                "Copilot built-in tools are disabled; use MateClaw tool authorization."))));
        config.setGitHub(new SessionGitHubOptions().setTokenProvider(args -> {
            String token = configuredToken();
            if (token == null) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("Copilot runtime credential is not configured"));
            }
            return CompletableFuture.completedFuture(
                    GitHubTokenProviderResult.token(token, TOKEN_LIFETIME_SECONDS));
        }));
        return client.createSession(config);
    }

    public CompletableFuture<AgentSessionLease> acquireAgentSession(Long agentId, CreateSessionOptions config) {
        AgentSessionState state = agentSessions.computeIfAbsent(agentId, ignored -> new AgentSessionState());
        CompletableFuture<AgentSessionLease> result = new CompletableFuture<>();
        CompletableFuture<Void> done = new CompletableFuture<>();
        CompletableFuture<Void> previous;
        synchronized (state) {
            previous = state.tail;
            state.tail = done;
            state.pending++;
        }
        previous.whenComplete((ignored, previousFailure) -> {
            if (result.isCancelled()) {
                release(state, done);
                return;
            }
            CompletableFuture<CopilotSession> session;
            boolean fresh;
            synchronized (state) {
                if (state.failure != null) {
                    release(state, done);
                    result.completeExceptionally(state.failure);
                    return;
                }
                fresh = state.session == null;
                if (fresh) {
                    try {
                        state.model = config.getModel();
                        state.systemMessage = config.getSystemMessage() == null
                                ? "" : config.getSystemMessage().getContent();
                        state.hasTools = config.getTools() != null
                                && config.getTools().getDefinitions() != null
                                && !config.getTools().getDefinitions().isEmpty();
                        state.session = createSession(config);
                        if (state.session == null) {
                            state.session = CompletableFuture.failedFuture(
                                    new IllegalStateException("Copilot runtime returned no session future"));
                        }
                    } catch (Throwable failure) {
                        state.session = CompletableFuture.failedFuture(failure);
                    }
                }
                session = state.session;
            }
            session.whenComplete((value, failure) -> {
                if (failure != null || value == null) {
                    release(state, done);
                    result.completeExceptionally(failure != null ? failure
                            : new IllegalStateException("Copilot runtime returned no session"));
                    return;
                }
                AgentSessionLease lease = new AgentSessionLease(state, done, value, fresh);
                if (!result.complete(lease)) lease.close();
            });
        });
        return result;
    }

    public boolean renewAgentSession(Long agentId) {
        AgentSessionState state = agentSessions.get(agentId);
        if (state == null) return true;
        synchronized (state) {
            if (state.pending != 0) return false;
            if (state.session != null && !state.session.isCompletedExceptionally()
                    && !state.session.isCancelled()) {
                CopilotSession session = state.session.getNow(null);
                if (session != null) session.close();
            }
            state.session = null;
            state.model = null;
            state.systemMessage = null;
            state.hasTools = false;
            state.messages = List.of();
            state.failure = null;
            return true;
        }
    }

    private static void release(AgentSessionState state, CompletableFuture<Void> done) {
        synchronized (state) {
            state.pending--;
        }
        done.complete(null);
    }

    private static final class AgentSessionState {
        private CompletableFuture<Void> tail = CompletableFuture.completedFuture(null);
        private CompletableFuture<CopilotSession> session;
        private String model;
        private String systemMessage;
        private boolean hasTools;
        private List<Map<String, Object>> messages = List.of();
        private Throwable failure;
        private int pending;
    }

    public static final class AgentSessionLease implements AutoCloseable {
        private final AgentSessionState state;
        private final CompletableFuture<Void> done;
        private final CopilotSession session;
        private final boolean fresh;
        private final AtomicBoolean closed = new AtomicBoolean();

        private AgentSessionLease(AgentSessionState state, CompletableFuture<Void> done,
                CopilotSession session, boolean fresh) {
            this.state = state;
            this.done = done;
            this.session = session;
            this.fresh = fresh;
        }

        public CopilotSession session() { return session; }
        public boolean fresh() { return fresh; }
        String model() { return state.model; }
        void model(String value) { state.model = value; }
        String systemMessage() { return state.systemMessage; }
        void systemMessage(String value) { state.systemMessage = value; }
        boolean hasTools() { return state.hasTools; }
        void hasTools(boolean value) { state.hasTools = value; }
        List<Map<String, Object>> messages() { return state.messages; }
        void messages(List<Map<String, Object>> value) { state.messages = List.copyOf(value); }
        void poison(Throwable value) { state.failure = value; }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) release(state, done);
        }
    }

    public List<Model> listModels() {
        if (!hasUsableCredential()) {
            throw new IllegalStateException("Copilot runtime credential is not configured");
        }
        return client.listModels().join();
    }

    @PreDestroy
    public void close() {
        client.close();
    }

    private String configuredToken() {
        return configuredToken(properties);
    }

    private static String configuredToken(CopilotProperties properties) {
        String token = properties.getGithubToken();
        return token == null || token.isBlank() ? null : token.trim();
    }
}
