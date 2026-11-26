package vip.mate.llm.chatmodel;

import com.microsoft.copilot.CopilotClient;
import com.microsoft.copilot.CopilotSession;
import com.microsoft.copilot.rpc.CopilotClientOptions;
import com.microsoft.copilot.rpc.CopilotClientMode;
import com.microsoft.copilot.rpc.GitHubTokenProviderArgs;
import com.microsoft.copilot.rpc.CreateSessionOptions;
import com.microsoft.copilot.rpc.SessionToolOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import vip.mate.llm.copilot.CopilotDiagnosticRecorder;
import vip.mate.llm.copilot.CopilotProperties;
import vip.mate.llm.copilot.CopilotRequestHandlerAdapter;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CopilotRuntimeManagerTest {

    @Mock
    private CopilotClient client;

    @ParameterizedTest
    @ValueSource(strings = {"", "server-token"})
    @DisplayName("Production construction satisfies the real SDK EMPTY-mode requirements")
    void productionConstructorAcceptsEmptyModeWithOrWithoutCredential(String token) {
        CopilotProperties properties = new CopilotProperties();
        properties.setGithubToken(token);
        CopilotRuntimeManager manager = new CopilotRuntimeManager(
                properties, new CopilotDiagnosticRecorder(properties));
        try {
            assertEquals(!token.isEmpty(), manager.hasUsableCredential());
            if (token.isEmpty()) {
                manager.start();
                assertThrows(
                        IllegalStateException.class,
                        () -> manager.createSession(new CreateSessionOptions()));
            }
        } finally {
            manager.close();
        }
    }

    @Test
    @DisplayName("Copilot credential is absent by default and session creation fails explicitly")
    void missingCredentialDisablesSessions() {
        CopilotRuntimeManager manager = new CopilotRuntimeManager(new CopilotProperties(), client);

        assertFalse(manager.hasUsableCredential());
        assertThrows(IllegalStateException.class, () -> manager.createSession(new CreateSessionOptions()));
    }

    @Test
    @DisplayName("Managed client starts with credentials and closes at shutdown")
    void clientLifecycleStartsAndStops() {
        CopilotProperties properties = new CopilotProperties();
        properties.setGithubToken("server-token");
        when(client.start()).thenReturn(CompletableFuture.completedFuture(null));
        CopilotRuntimeManager manager = new CopilotRuntimeManager(properties, client);

        manager.start();
        manager.close();

        verify(client).start();
        verify(client).close();
    }

    @Test
    @DisplayName("Each model call gets an isolated session with the server token callback")
    void createsIndependentSessions() {
        CopilotProperties properties = new CopilotProperties();
        properties.setGithubToken("server-token");
        CopilotSession firstSession = org.mockito.Mockito.mock(CopilotSession.class);
        CopilotSession secondSession = org.mockito.Mockito.mock(CopilotSession.class);
        when(client.createSession(any(CreateSessionOptions.class))).thenReturn(
                CompletableFuture.completedFuture(firstSession),
                CompletableFuture.completedFuture(secondSession));
        CopilotRuntimeManager manager = new CopilotRuntimeManager(properties, client);
        CreateSessionOptions firstConfig = new CreateSessionOptions();
        CreateSessionOptions secondConfig = new CreateSessionOptions();

        assertEquals(firstSession, manager.createSession(firstConfig).join());
        assertEquals(secondSession, manager.createSession(secondConfig).join());
        assertNotSame(firstConfig, secondConfig);

        ArgumentCaptor<CreateSessionOptions> configs = ArgumentCaptor.forClass(CreateSessionOptions.class);
        verify(client, times(2)).createSession(configs.capture());
        assertNotSame(configs.getAllValues().get(0), configs.getAllValues().get(1));
        assertTrue(configs.getAllValues().stream()
                .allMatch(config -> config.getGitHub().getTokenProvider() != null));
        assertEquals("server-token", firstConfig.getGitHub().getTokenProvider()
                .getToken(new GitHubTokenProviderArgs("github.com", "session-1", null))
                .join().getAccessToken());
    }

    @Test
    void agentSessionsAreReusedUntilExplicitRenewal() {
        CopilotProperties properties = new CopilotProperties();
        properties.setGithubToken("server-token");
        CopilotSession first = org.mockito.Mockito.mock(CopilotSession.class);
        CopilotSession renewed = org.mockito.Mockito.mock(CopilotSession.class);
        when(client.createSession(any(CreateSessionOptions.class))).thenReturn(
                CompletableFuture.completedFuture(first), CompletableFuture.completedFuture(renewed));
        CopilotRuntimeManager manager = new CopilotRuntimeManager(properties, client);

        var firstLease = manager.acquireAgentSession(7L, new CreateSessionOptions()).join();
        assertEquals(first, firstLease.session());
        firstLease.close();
        var secondLease = manager.acquireAgentSession(7L, new CreateSessionOptions()).join();
        assertEquals(first, secondLease.session());
        secondLease.close();
        assertTrue(manager.renewAgentSession(7L));
        verify(first).close();
        var thirdLease = manager.acquireAgentSession(7L, new CreateSessionOptions()).join();
        assertEquals(renewed, thirdLease.session());
        thirdLease.close();
        verify(client, times(2)).createSession(any(CreateSessionOptions.class));
    }

    @Test
    void agentSessionCallsQueueAndRenewCannotInterruptThem() {
        CopilotProperties properties = new CopilotProperties();
        properties.setGithubToken("server-token");
        CopilotSession session = org.mockito.Mockito.mock(CopilotSession.class);
        when(client.createSession(any(CreateSessionOptions.class)))
                .thenReturn(CompletableFuture.completedFuture(session));
        CopilotRuntimeManager manager = new CopilotRuntimeManager(properties, client);

        var first = manager.acquireAgentSession(7L, new CreateSessionOptions()).join();
        var second = manager.acquireAgentSession(7L, new CreateSessionOptions());
        assertFalse(second.isDone());
        assertFalse(manager.renewAgentSession(7L));
        first.close();
        var secondLease = second.join();
        assertEquals(session, secondLease.session());
        assertFalse(manager.renewAgentSession(7L));
        secondLease.close();
        assertTrue(manager.renewAgentSession(7L));
    }

    @Test
    void distinctAgentsHaveSeparateSessionsAndQueues() {
        CopilotProperties properties = new CopilotProperties();
        properties.setGithubToken("server-token");
        CopilotSession first = org.mockito.Mockito.mock(CopilotSession.class);
        CopilotSession second = org.mockito.Mockito.mock(CopilotSession.class);
        when(client.createSession(any(CreateSessionOptions.class))).thenReturn(
                CompletableFuture.completedFuture(first), CompletableFuture.completedFuture(second));
        CopilotRuntimeManager manager = new CopilotRuntimeManager(properties, client);

        var firstLease = manager.acquireAgentSession(7L, new CreateSessionOptions()).join();
        var secondLease = manager.acquireAgentSession(8L, new CreateSessionOptions()).join();
        assertEquals(first, firstLease.session());
        assertEquals(second, secondLease.session());
        firstLease.close();
        secondLease.close();
    }

    @Test
    void cancellingQueuedCallDoesNotBlockLaterCalls() {
        CopilotProperties properties = new CopilotProperties();
        properties.setGithubToken("server-token");
        CopilotSession session = org.mockito.Mockito.mock(CopilotSession.class);
        when(client.createSession(any(CreateSessionOptions.class)))
                .thenReturn(CompletableFuture.completedFuture(session));
        CopilotRuntimeManager manager = new CopilotRuntimeManager(properties, client);

        var first = manager.acquireAgentSession(7L, new CreateSessionOptions()).join();
        var cancelled = manager.acquireAgentSession(7L, new CreateSessionOptions());
        var third = manager.acquireAgentSession(7L, new CreateSessionOptions());
        assertTrue(cancelled.cancel(false));
        first.close();
        var thirdLease = third.join();
        assertEquals(session, thirdLease.session());
        thirdLease.close();
        assertTrue(manager.renewAgentSession(7L));
    }

    @Test
    @DisplayName("Managed sessions disable SDK capabilities and reject permission requests")
    void sessionsCannotUseSdkToolsOrPersistHistory() {
        CopilotProperties properties = new CopilotProperties();
        properties.setGithubToken("server-token");
        when(client.createSession(any(CreateSessionOptions.class)))
                .thenReturn(CompletableFuture.completedFuture(org.mockito.Mockito.mock(CopilotSession.class)));
        CopilotRuntimeManager manager = new CopilotRuntimeManager(properties, client);
        CreateSessionOptions config = new CreateSessionOptions();

        manager.createSession(config).join();

        assertTrue(config.getTools().getAvailableTools().isEmpty());
        assertFalse(config.getState().getEnableCrossSessionStore().orElse(true));
        assertFalse(config.getEnableConfigDiscovery().orElse(true));
        assertFalse(config.getSkills().getEnabled().orElse(true));
        assertFalse(config.getEvents().getIncludeSubAgentStreamingEvents().orElse(true));
        assertEquals("reject", config.getPermissions().getOnRequest().handle(null, null).join().getKind());
    }

    @Test
    @DisplayName("Sessions allow only registered capture tools, not caller-requested SDK built-ins")
    void registeredCaptureToolsRemainAvailableWithoutEnablingSdkBuiltIns() {
        CopilotProperties properties = new CopilotProperties();
        properties.setGithubToken("server-token");
        when(client.createSession(any(CreateSessionOptions.class)))
                .thenReturn(CompletableFuture.completedFuture(org.mockito.Mockito.mock(CopilotSession.class)));
        CopilotRuntimeManager manager = new CopilotRuntimeManager(properties, client);
        CreateSessionOptions config = new CreateSessionOptions()
                .setTools(new SessionToolOptions().setAvailableTools(List.of("bash", "view", "unknown"))
                .setDefinitions(List.of(
                        com.microsoft.copilot.rpc.ToolDefinition.create(
                                "tool_call", "Invoke a scoped MateClaw tool", Map.of("type", "object"),
                                invocation -> CompletableFuture.completedFuture(Map.of("captured", true))),
                        com.microsoft.copilot.rpc.ToolDefinition.create(
                                "lookup", "Look up information", Map.of("type", "object"),
                                invocation -> CompletableFuture.completedFuture(Map.of("captured", true))))));

        manager.createSession(config).join();

        assertEquals(List.of("tool_call", "lookup"), config.getTools().getAvailableTools());
        assertEquals("reject", config.getPermissions().getOnRequest().handle(null, null).join().getKind());
        assertFalse(config.getSkills().getEnabled().orElse(true));
        assertFalse(config.getState().getEnableCrossSessionStore().orElse(true));
    }

    @Test
    @DisplayName("Managed client uses the configured token without ambient CLI capabilities")
    void clientOptionsUseServerTokenAndEmptyMode() {
        CopilotProperties properties = new CopilotProperties();
        properties.setGithubToken("server-token");

        CopilotClientOptions options =
                CopilotRuntimeManager.clientOptions(properties, new CopilotDiagnosticRecorder(properties));

        assertEquals("server-token", options.getGitHub().getToken());
        assertEquals(CopilotClientMode.EMPTY, options.getMode());
        assertFalse(options.getGitHub().getUseLoggedInUser().orElse(true));
    }

    @Test
    @DisplayName("SDK session authentication failures remain explicit and are not retried")
    void sessionCreationFailureIsPropagatedWithoutRetry() {
        CopilotProperties properties = new CopilotProperties();
        properties.setGithubToken("server-token");
        IllegalStateException authFailure = new IllegalStateException("authentication failed");
        when(client.createSession(any(CreateSessionOptions.class)))
                .thenReturn(CompletableFuture.failedFuture(authFailure));
        CopilotRuntimeManager manager = new CopilotRuntimeManager(properties, client);

        CompletionException failure = org.junit.jupiter.api.Assertions.assertThrows(
                CompletionException.class,
                () -> manager.createSession(new CreateSessionOptions()).join());

        assertEquals(authFailure, failure.getCause());
        verify(client, times(1)).createSession(any(CreateSessionOptions.class));
    }

    @Test
    @DisplayName("Request observation handler is installed only when diagnostics are enabled")
    void requestHandlerIsOptIn() {
        CopilotProperties properties = new CopilotProperties();
        CopilotDiagnosticRecorder recorder = new CopilotDiagnosticRecorder(properties);

        CopilotClientOptions disabledOptions =
                CopilotRuntimeManager.clientOptions(properties, recorder);
        assertNull(disabledOptions.getModels().getRequestHandler());

        properties.getDiagnostics().setEnabled(true);
        CopilotClientOptions enabledOptions =
                CopilotRuntimeManager.clientOptions(properties, recorder);
        org.junit.jupiter.api.Assertions.assertInstanceOf(
                CopilotRequestHandlerAdapter.class, enabledOptions.getModels().getRequestHandler());
    }

    @Test
    @DisplayName("Diagnostic settings default to disabled with bounded retention")
    void diagnosticPropertiesHaveSafeDefaults() {
        CopilotProperties.Diagnostics diagnostics = new CopilotProperties().getDiagnostics();

        assertFalse(diagnostics.isEnabled());
        assertEquals(10_485_760L, diagnostics.getMaxBytesPerRun());
        assertEquals(7, diagnostics.getRetentionDays());
    }
}
