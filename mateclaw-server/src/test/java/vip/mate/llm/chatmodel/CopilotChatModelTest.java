package vip.mate.llm.chatmodel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.copilot.CopilotSession;
import com.microsoft.copilot.CopilotClient;
import com.microsoft.copilot.SystemMessageMode;
import com.microsoft.copilot.generated.AssistantMessageDeltaEvent;
import com.microsoft.copilot.generated.AssistantMessageDeltaEvent.AssistantMessageDeltaEventData;
import com.microsoft.copilot.generated.AssistantMessageEvent;
import com.microsoft.copilot.generated.AssistantMessageEvent.AssistantMessageEventData;
import com.microsoft.copilot.generated.AssistantReasoningDeltaEvent;
import com.microsoft.copilot.generated.AssistantReasoningDeltaEvent.AssistantReasoningDeltaEventData;
import com.microsoft.copilot.generated.AssistantUsageEvent;
import com.microsoft.copilot.generated.AssistantUsageEvent.AssistantUsageEventData;
import com.microsoft.copilot.generated.AssistantMessageToolRequest;
import com.microsoft.copilot.generated.SessionEvent;
import com.microsoft.copilot.rpc.MessageOptions;
import com.microsoft.copilot.rpc.BlobAttachment;
import com.microsoft.copilot.rpc.CreateSessionOptions;
import com.microsoft.copilot.rpc.ToolInvocation;
import java.io.Closeable;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.content.Media;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import reactor.core.Disposable;
import reactor.core.scheduler.Schedulers;
import vip.mate.llm.chatmodel.CopilotRuntimeManager;
import org.springframework.util.MimeTypeUtils;
import vip.mate.llm.copilot.CopilotProperties;

class CopilotChatModelTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void independentSessionReplacesSdkSystemPromptWithApplicationInstructions() {
        var fixture = fixture(List.of());
        fixture.model.call(new Prompt(List.of(
                new SystemMessage("application rules"), new UserMessage("hello"))));

        var system = fixture.sessionConfig.get().getSystemMessage();
        assertEquals(SystemMessageMode.REPLACE, system.getMode());
        assertEquals("application rules", system.getContent());
    }

    @Test
    void sharedSessionReplacesSdkSystemPromptWithApplicationInstructions() {
        CopilotClient client = mock(CopilotClient.class);
        CopilotSession session = mock(CopilotSession.class);
        var properties = new CopilotProperties();
        properties.setGithubToken("test-token");
        var manager = new CopilotRuntimeManager(properties, client);
        when(client.createSession(any(CreateSessionOptions.class)))
                .thenReturn(CompletableFuture.completedFuture(session));
        when(session.on(any(Consumer.class))).thenReturn((Closeable) () -> {});
        when(session.sendAndWait(any(MessageOptions.class)))
                .thenReturn(CompletableFuture.completedFuture(response("answer")));

        new CopilotChatModel(manager, "gpt-test", 7L).call(
                new Prompt(List.of(new SystemMessage("application rules"), new UserMessage("hello"))));

        var config = org.mockito.ArgumentCaptor.forClass(CreateSessionOptions.class);
        verify(client).createSession(config.capture());
        assertEquals(SystemMessageMode.REPLACE, config.getValue().getSystemMessage().getMode());
        assertEquals("application rules", config.getValue().getSystemMessage().getContent());
    }

    @Test
    void capturesOneToolCallWithoutInvokingItsBusinessCallback() throws Exception {
        ToolCallback callback = tool("lookup");
        var fixture = fixture(List.of(invocation("call-1", "lookup", "{\"q\":\"x\"}")));

        AssistantMessage output = fixture.model.stream(prompt(callback)).blockFirst().getResult().getOutput();

        assertEquals(1, output.getToolCalls().size());
        assertEquals("call-1", output.getToolCalls().get(0).id());
        assertEquals("lookup", output.getToolCalls().get(0).name());
        assertEquals("{\"q\":\"x\"}", output.getToolCalls().get(0).arguments());
        verify(callback, never()).call(any(String.class));
    }

    @Test
    void preservesEveryToolCallInCaptureOrder() throws Exception {
        var fixture = fixture(List.of(
                invocation("call-1", "lookup", "{\"q\":\"a\"}"),
                invocation("call-2", "lookup", "{\"q\":\"b\"}")));

        AssistantMessage output = fixture.model.stream(prompt(tool("lookup"))).blockFirst().getResult().getOutput();

        assertEquals(List.of("call-1", "call-2"),
                output.getToolCalls().stream().map(AssistantMessage.ToolCall::id).toList());
        assertEquals(List.of("{\"q\":\"a\"}", "{\"q\":\"b\"}"),
                output.getToolCalls().stream().map(AssistantMessage.ToolCall::arguments).toList());
    }

    @Test
    void rejectsUnknownToolNames() throws Exception {
        var fixture = fixture(List.of(invocation("call-1", "unknown", "{}")));
        assertThrows(RuntimeException.class, () -> fixture.model.stream(prompt(tool("lookup"))).blockFirst());
    }

    @Test
    void rejectsMalformedToolArguments() throws Exception {
        var fixture = fixture(List.of(new ToolInvocation()
                .setToolCallId("call-1")
                .setToolName("lookup")
                .setArguments(JSON.readTree("null"))));
        assertThrows(RuntimeException.class, () -> fixture.model.stream(prompt(tool("lookup"))).blockFirst());
    }

    @Test
    void rejectsDuplicateToolCallIdsInsteadOfReturningAPartialBatch() throws Exception {
        var fixture = fixture(List.of(
                invocation("call-1", "lookup", "{\"q\":\"a\"}"),
                invocation("call-1", "lookup", "{\"q\":\"b\"}")));
        assertThrows(RuntimeException.class, () -> fixture.model.stream(prompt(tool("lookup"))).blockFirst());
    }

    @Test
    void rejectsCapturedToolFailureEvenWhenSdkCompletesTheTurn() throws Exception {
        var fixture = fixture(List.of(invocation("call-1", "unknown", "{}")));

        assertThrows(RuntimeException.class, () -> fixture.model.stream(prompt(tool("lookup"))).blockLast());
    }

    @Test
    void propagatesTerminalHandlerFailureWithoutReturningCapturedCalls() throws Exception {
        var fixture = fixture(List.of(invocation("call-1", "lookup", "{}")));
        when(fixture.session.sendAndWait(any(MessageOptions.class)))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("terminal failure")));

        assertThrows(RuntimeException.class, () -> fixture.model.stream(prompt(tool("lookup"))).blockFirst());
        verify(fixture.session, times(1)).sendAndWait(any(MessageOptions.class));
    }

    @Test
    void propagatesTimeoutAuthTransportAndSdkFailuresAndClosesEachSession() {
        List<Throwable> failures = List.of(
                new TimeoutException("timeout"),
                new SecurityException("auth failure"),
                new IOException("transport failure"),
                new IllegalStateException("SDK failure"));
        for (Throwable failure : failures) {
            var fixture = fixture(List.of());
            when(fixture.session.sendAndWait(any(MessageOptions.class)))
                    .thenReturn(CompletableFuture.<AssistantMessageEvent>failedFuture(failure));

            assertThrows(RuntimeException.class, () -> fixture.model.stream(prompt(tool("lookup"))).blockLast());

            verify(fixture.session).close();
        }
    }

    @Test
    void rejectsSuccessfulSdkFutureWithoutTerminalMessageData() {
        var fixture = fixture(List.of());
        when(fixture.session.sendAndWait(any(MessageOptions.class)))
                .thenReturn(CompletableFuture.completedFuture(null));

        assertThrows(RuntimeException.class, () -> fixture.model.stream(prompt(tool("lookup"))).blockLast());
    }

    @Test
    void preservesPromptRolesOrderToolCallsAndToolResponses() throws Exception {
        var fixture = fixture(List.of());
        AssistantMessage assistant = AssistantMessage.builder()
                .content("Searching")
                .toolCalls(List.of(new AssistantMessage.ToolCall(
                        "call-1", "function", "lookup", "{\"q\":\"x\"}")))
                .build();
        ToolResponseMessage observation = ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("call-1", "lookup", "found")))
                .build();
        Prompt prompt = new Prompt(
                List.of(new SystemMessage("rules"), new UserMessage("first"), assistant,
                        observation, new UserMessage("continue")),
                ToolCallingChatOptions.builder().toolCallbacks(List.of(tool("lookup"))).build());

        fixture.model.stream(prompt).blockLast();

        var encoded = JSON.readTree(fixture.messageOptions.get().getPrompt());
        assertEquals(List.of("user", "assistant", "tool", "user"),
                encoded.findValuesAsText("role"));
        assertEquals("rules", fixture.sessionConfig.get().getSystemMessage() == null
                ? null
                : fixture.sessionConfig.get().getSystemMessage().getContent());
        assertEquals("continue", encoded.get(3).get("content").asText());
        assertEquals("call-1", encoded.get(1).get("toolCalls").get(0).get("id").asText());
        assertEquals("call-1", encoded.get(2).get("toolResponses").get(0).get("id").asText());
        assertEquals(Map.of("type", "object"),
                fixture.sessionConfig.get().getTools().getDefinitions().get(0).parameters());
    }

    @Test
    void sendsUserImageMediaAsSdkBlobAttachment() {
        byte[] image = {1, 2, 3, 4};
        Media media = Media.builder()
                .mimeType(MimeTypeUtils.IMAGE_PNG)
                .data(image)
                .name("diagram.png")
                .build();
        var fixture = fixture(List.of());
        Prompt prompt = new Prompt(UserMessage.builder()
                .text("describe")
                .media(List.of(media))
                .build());

        fixture.model.stream(prompt).blockLast();

        assertNotNull(fixture.messageOptions.get().getAttachments());
        BlobAttachment attachment =
                org.junit.jupiter.api.Assertions.assertInstanceOf(
                        BlobAttachment.class, fixture.messageOptions.get().getAttachments().getFirst());
        assertEquals("image/png", attachment.getMimeType());
        assertEquals("diagram.png", attachment.getDisplayName());
        assertArrayEquals(image, java.util.Base64.getDecoder().decode(attachment.getData()));
    }

    @Test
    void emitsTextDeltasInOrderAndCarriesReasoningAndUsageMetadata() {
        var fixture = fixture(List.of(), List.of(
                messageDelta("Hello"),
                reasoningDelta("considering"),
                messageDelta(" world"),
                usage(7L, 3L, 2L)), "Hello world");

        List<org.springframework.ai.chat.model.ChatResponse> responses =
                fixture.model.stream(prompt(tool("lookup"))).collectList().block();

        assertEquals(List.of("Hello", " world"), responses.stream()
                .map(response -> response.getResult().getOutput().getText())
                .filter(text -> !text.isEmpty())
                .toList());
        assertEquals("considering", responses.stream()
                .map(response -> response.getResult().getOutput().getMetadata().get("reasoningContent"))
                .filter(String.class::isInstance)
                .findFirst().orElseThrow());
        ChatResponseMetadata metadata = responses.getLast().getMetadata();
        assertEquals(7, metadata.getUsage().getPromptTokens());
        assertEquals(3, metadata.getUsage().getCompletionTokens());
    }

    @Test
    void emitsTerminalTextWhenSdkDoesNotSendTextDeltas() {
        var fixture = fixture(List.of(), List.of(), "complete");

        List<org.springframework.ai.chat.model.ChatResponse> responses =
                fixture.model.stream(prompt(tool("lookup"))).collectList().block();

        assertEquals(1, responses.size());
        assertEquals("complete", responses.getFirst().getResult().getOutput().getText());
    }

    @Test
    void emitsEmptyResponseForSuccessfulEmptyTerminalCompletion() {
        var fixture = fixture(List.of(), List.of(), "");

        List<org.springframework.ai.chat.model.ChatResponse> responses =
                fixture.model.stream(prompt(tool("lookup"))).collectList().block();

        assertEquals(1, responses.size());
        assertEquals("", responses.getFirst().getResult().getOutput().getText());
    }

    @Test
    void cancellationAbortsAndClosesAnActiveSession() {
        var fixture = fixture(List.of());
        CompletableFuture<AssistantMessageEvent> pending = new CompletableFuture<>();
        when(fixture.session.sendAndWait(any(MessageOptions.class))).thenReturn(pending);
        when(fixture.session.abort()).thenReturn(CompletableFuture.completedFuture(null));
        AtomicInteger terminalSignals = new AtomicInteger();

        Disposable subscription = fixture.model.stream(prompt(tool("lookup")))
                .doFinally(signal -> terminalSignals.incrementAndGet())
                .subscribe();
        fixture.listener.get().accept(messageDelta("partial"));
        subscription.dispose();

        assertEquals(1, terminalSignals.get());
        verify(fixture.session).abort();
        verify(fixture.session).close();
    }

    @Test
    void cancellationDuringSessionCreationClosesLateSessionWithoutStartingRequest() throws Exception {
        CopilotRuntimeManager manager = mock(CopilotRuntimeManager.class);
        CopilotSession session = mock(CopilotSession.class);
        when(session.abort()).thenReturn(CompletableFuture.completedFuture(null));
        CompletableFuture<CopilotSession> pendingSession = new CompletableFuture<>();
        CountDownLatch sessionRequested = new CountDownLatch(1);
        when(manager.createSession(any(CreateSessionOptions.class))).thenAnswer(call -> {
            sessionRequested.countDown();
            return pendingSession;
        });
        CopilotChatModel model = new CopilotChatModel(manager, "gpt-test");

        Disposable subscription = model.stream(prompt(tool("lookup")))
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe();
        assertTrue(sessionRequested.await(5, TimeUnit.SECONDS));
        subscription.dispose();
        pendingSession.complete(session);

        verify(session, org.mockito.Mockito.timeout(2_000)).close();
        verify(session, never()).on(any(Consumer.class));
        verify(session, never()).sendAndWait(any(MessageOptions.class));
    }

    @Test
    void cancellationClosesSessionWithoutWaitingForAbortAcknowledgement() {
        var fixture = fixture(List.of());
        when(fixture.session.sendAndWait(any(MessageOptions.class)))
                .thenReturn(new CompletableFuture<>());
        when(fixture.session.abort()).thenReturn(new CompletableFuture<>());
        Disposable subscription = fixture.model.stream(prompt(tool("lookup"))).subscribe();

        subscription.dispose();

        verify(fixture.session).abort();
        verify(fixture.session).close();
    }

    @Test
    void synchronousAbortFailureStillClosesTheSession() {
        var fixture = fixture(List.of());
        when(fixture.session.sendAndWait(any(MessageOptions.class)))
                .thenReturn(new CompletableFuture<>());
        when(fixture.session.abort()).thenThrow(new IllegalStateException("abort failed"));
        Disposable subscription = fixture.model.stream(prompt(tool("lookup"))).subscribe();

        assertDoesNotThrow(subscription::dispose);

        verify(fixture.session).close();
    }

    @Test
    void cancellationRacingSuccessfulCompletionProducesOneTerminalSignalAndOneCleanup() throws Exception {
        var fixture = fixture(List.of());
        CompletableFuture<AssistantMessageEvent> pending = new CompletableFuture<>();
        when(fixture.session.sendAndWait(any(MessageOptions.class))).thenReturn(pending);
        when(fixture.session.abort()).thenReturn(CompletableFuture.completedFuture(null));
        AtomicInteger terminalSignals = new AtomicInteger();
        Disposable subscription = fixture.model.stream(prompt(tool("lookup")))
                .doFinally(signal -> terminalSignals.incrementAndGet())
                .subscribe();
        CyclicBarrier barrier = new CyclicBarrier(3);
        Thread cancel = Thread.ofPlatform().start(() -> {
            await(barrier);
            subscription.dispose();
        });
        Thread complete = Thread.ofPlatform().start(() -> {
            await(barrier);
            pending.complete(response("done"));
        });
        barrier.await(2, TimeUnit.SECONDS);
        cancel.join();
        complete.join();

        assertEquals(1, terminalSignals.get());
        verify(fixture.session, times(1)).close();
    }

    @Test
    void concurrentRequestsUseIndependentSessionsAndPromptState() throws Exception {
        CopilotRuntimeManager manager = mock(CopilotRuntimeManager.class);
        CopilotSession firstSession = mock(CopilotSession.class);
        CopilotSession secondSession = mock(CopilotSession.class);
        when(firstSession.on(any(Consumer.class))).thenReturn((Closeable) () -> {});
        when(secondSession.on(any(Consumer.class))).thenReturn((Closeable) () -> {});
        when(manager.createSession(any(CreateSessionOptions.class)))
                .thenReturn(
                        CompletableFuture.completedFuture(firstSession),
                        CompletableFuture.completedFuture(secondSession));
        CompletableFuture<AssistantMessageEvent> firstResponse = new CompletableFuture<>();
        CompletableFuture<AssistantMessageEvent> secondResponse = new CompletableFuture<>();
        when(firstSession.sendAndWait(any(MessageOptions.class))).thenReturn(firstResponse);
        when(secondSession.sendAndWait(any(MessageOptions.class))).thenReturn(secondResponse);
        CopilotChatModel model = new CopilotChatModel(manager, "gpt-test");
        var first = model.stream(new Prompt("first request")).collectList().toFuture();
        var second = model.stream(new Prompt("second request")).collectList().toFuture();
        firstResponse.complete(response("first result"));
        secondResponse.complete(response("second result"));

        assertEquals("first result", first.get(5, TimeUnit.SECONDS).getFirst().getResult().getOutput().getText());
        assertEquals("second result", second.get(5, TimeUnit.SECONDS).getFirst().getResult().getOutput().getText());
        verify(manager, times(2)).createSession(any(CreateSessionOptions.class));
        verify(firstSession).close();
        verify(secondSession).close();
    }

    @Test
    void agentModelReusesSessionForSuccessiveCalls() {
        CopilotClient client = mock(CopilotClient.class);
        CopilotSession session = mock(CopilotSession.class);
        var properties = new CopilotProperties();
        properties.setGithubToken("test-token");
        var manager = new CopilotRuntimeManager(properties, client);
        when(client.createSession(any(CreateSessionOptions.class)))
                .thenReturn(CompletableFuture.completedFuture(session));
        when(session.on(any(Consumer.class))).thenReturn((Closeable) () -> {});
        when(session.sendAndWait(any(MessageOptions.class)))
                .thenReturn(CompletableFuture.completedFuture(response("answer")));
        CopilotChatModel model = new CopilotChatModel(manager, "gpt-test", 7L);

        assertEquals("answer", model.call(new Prompt("first")).getResult().getOutput().getText());
        assertEquals("answer", model.call(new Prompt("second")).getResult().getOutput().getText());
        verify(client).createSession(any(CreateSessionOptions.class));
        verify(session, times(2)).sendAndWait(any(MessageOptions.class));
        verify(session, never()).close();
    }

    @Test
    void reusedSessionReceivesChangedSystemInstructionsAndModel() throws Exception {
        CopilotClient client = mock(CopilotClient.class);
        CopilotSession session = mock(CopilotSession.class);
        var properties = new CopilotProperties();
        properties.setGithubToken("test-token");
        var manager = new CopilotRuntimeManager(properties, client);
        when(client.createSession(any(CreateSessionOptions.class)))
                .thenReturn(CompletableFuture.completedFuture(session));
        when(session.on(any(Consumer.class))).thenReturn((Closeable) () -> {});
        when(session.setModel("second-model")).thenReturn(CompletableFuture.completedFuture(null));
        when(session.sendAndWait(any(MessageOptions.class)))
                .thenReturn(CompletableFuture.completedFuture(response("answer")));
        new CopilotChatModel(manager, "first-model", 7L).call(
                new Prompt(List.of(new SystemMessage("first rules"), new UserMessage("first"))));
        new CopilotChatModel(manager, "second-model", 7L).call(
                new Prompt(List.of(new SystemMessage("new rules"), new UserMessage("second"))));
        var sent = org.mockito.ArgumentCaptor.forClass(MessageOptions.class);
        verify(session, times(2)).sendAndWait(sent.capture());
        var second = JSON.readTree(sent.getAllValues().get(1).getPrompt());
        assertEquals("system", second.get(0).get("role").asText());
        assertEquals("new rules", second.get(0).get("content").asText());
        assertEquals("second", second.get(1).get("content").asText());
        verify(session).setModel("second-model");
        verify(client).createSession(any(CreateSessionOptions.class));
    }

    @Test
    void sharedHistoryDoesNotDropChangedImageWithIdenticalText() {
        CopilotClient client = mock(CopilotClient.class);
        CopilotSession session = mock(CopilotSession.class);
        var properties = new CopilotProperties();
        properties.setGithubToken("test-token");
        var manager = new CopilotRuntimeManager(properties, client);
        when(client.createSession(any(CreateSessionOptions.class)))
                .thenReturn(CompletableFuture.completedFuture(session));
        when(session.on(any(Consumer.class))).thenReturn((Closeable) () -> {});
        when(session.sendAndWait(any(MessageOptions.class)))
                .thenReturn(CompletableFuture.completedFuture(response("answer")));
        var model = new CopilotChatModel(manager, "gpt-test", 7L);
        var firstImage = Media.builder().mimeType(MimeTypeUtils.IMAGE_PNG).data(new byte[]{1}).build();
        var changedImage = Media.builder().mimeType(MimeTypeUtils.IMAGE_PNG).data(new byte[]{2}).build();
        model.call(new Prompt(UserMessage.builder().text("describe").media(List.of(firstImage)).build()));
        model.call(new Prompt(List.of(
                UserMessage.builder().text("describe").media(List.of(changedImage)).build(),
                new AssistantMessage("answer"), new UserMessage("continue"))));
        var sent = org.mockito.ArgumentCaptor.forClass(MessageOptions.class);
        verify(session, times(2)).sendAndWait(sent.capture());
        var attachments = sent.getAllValues().get(1).getAttachments();
        assertEquals(1, attachments.size());
        var attachment = (BlobAttachment) attachments.getFirst();
        assertArrayEquals(new byte[]{2}, java.util.Base64.getDecoder().decode(attachment.getData()));
    }

    @Test
    void sharedHistoryDoesNotResendUnchangedImage() throws Exception {
        CopilotClient client = mock(CopilotClient.class);
        CopilotSession session = mock(CopilotSession.class);
        var properties = new CopilotProperties();
        properties.setGithubToken("test-token");
        var manager = new CopilotRuntimeManager(properties, client);
        when(client.createSession(any(CreateSessionOptions.class)))
                .thenReturn(CompletableFuture.completedFuture(session));
        when(session.on(any(Consumer.class))).thenReturn((Closeable) () -> {});
        when(session.sendAndWait(any(MessageOptions.class)))
                .thenReturn(CompletableFuture.completedFuture(response("answer")));
        var model = new CopilotChatModel(manager, "gpt-test", 7L);
        var image = Media.builder().mimeType(MimeTypeUtils.IMAGE_PNG).data(new byte[]{1}).build();
        var user = UserMessage.builder().text("describe").media(List.of(image)).build();
        model.call(new Prompt(user));
        model.call(new Prompt(List.of(user, new AssistantMessage("answer"), new UserMessage("continue"))));
        var sent = org.mockito.ArgumentCaptor.forClass(MessageOptions.class);
        verify(session, times(2)).sendAndWait(sent.capture());
        var second = sent.getAllValues().get(1);
        assertTrue(second.getAttachments().isEmpty());
        var body = JSON.readTree(second.getPrompt());
        assertEquals(1, body.size());
        assertEquals("continue", body.get(0).get("content").asText());
    }

    @Test
    void lateAbortFailureDoesNotPoisonSessionAfterRequestFinishes() throws Exception {
        CopilotClient client = mock(CopilotClient.class);
        CopilotSession session = mock(CopilotSession.class);
        var properties = new CopilotProperties();
        properties.setGithubToken("test-token");
        var manager = new CopilotRuntimeManager(properties, client);
        when(client.createSession(any(CreateSessionOptions.class)))
                .thenReturn(CompletableFuture.completedFuture(session));
        when(session.on(any(Consumer.class))).thenReturn((Closeable) () -> {});
        var response = new CompletableFuture<AssistantMessageEvent>();
        var abort = new CompletableFuture<Void>();
        var sent = new CountDownLatch(1);
        when(session.sendAndWait(any(MessageOptions.class))).thenAnswer(call -> {
            sent.countDown();
            return response;
        });
        when(session.abort()).thenReturn(abort);
        var model = new CopilotChatModel(manager, "gpt-test", 7L);
        var subscription = model.stream(new Prompt("first")).subscribe();
        assertTrue(sent.await(2, TimeUnit.SECONDS));
        subscription.dispose();
        response.complete(response("answer"));
        try (var lease = manager.acquireAgentSession(7L, new CreateSessionOptions()).get(2, TimeUnit.SECONDS)) {
            assertNotNull(lease.session());
        }
        abort.completeExceptionally(new IOException("late abort failure"));
        assertDoesNotThrow(() -> {
            try (var lease = manager.acquireAgentSession(7L, new CreateSessionOptions()).get(2, TimeUnit.SECONDS)) {
                assertNotNull(lease.session());
            }
        });
    }

    @Test
    void reusedSessionReplacesToolsAndKeepsOnlyCurrentToolsAllowed() {
        CopilotClient client = mock(CopilotClient.class);
        CopilotSession session = mock(CopilotSession.class);
        var properties = new CopilotProperties();
        properties.setGithubToken("test-token");
        var manager = new CopilotRuntimeManager(properties, client);
        var rpcCaller = mock(com.microsoft.copilot.generated.rpc.RpcCaller.class);
        var rpc = new com.microsoft.copilot.generated.rpc.SessionRpc(rpcCaller, "session");
        when(session.getRpc()).thenReturn(rpc);
        when(session.getSessionId()).thenReturn("session");
        when(rpcCaller.invoke(any(String.class), any(), org.mockito.ArgumentMatchers.eq(
                com.microsoft.copilot.generated.rpc.SessionOptionsUpdateResult.class)))
                .thenReturn(CompletableFuture.completedFuture(
                        com.microsoft.copilot.generated.rpc.SessionOptionsUpdateResult.builder()
                                .success(true).build()));
        when(session.setTools(any())).thenReturn(CompletableFuture.completedFuture(null));
        when(client.createSession(any(CreateSessionOptions.class)))
                .thenReturn(CompletableFuture.completedFuture(session));
        when(session.on(any(Consumer.class))).thenReturn((Closeable) () -> {});
        when(session.sendAndWait(any(MessageOptions.class)))
                .thenReturn(CompletableFuture.completedFuture(response("answer")));
        var model = new CopilotChatModel(manager, "gpt-test", 7L);

        model.call(prompt(tool("lookup")));
        model.call(prompt(tool("other")));

        var config = org.mockito.ArgumentCaptor.forClass(CreateSessionOptions.class);
        verify(client).createSession(config.capture());
        assertEquals(List.of("lookup"), config.getValue().getTools().getAvailableTools());
        var updates = org.mockito.ArgumentCaptor.forClass(Object.class);
        verify(rpcCaller, times(2)).invoke(org.mockito.ArgumentMatchers.eq("session.options.update"),
                updates.capture(), org.mockito.ArgumentMatchers.eq(
                        com.microsoft.copilot.generated.rpc.SessionOptionsUpdateResult.class));
        var first = (com.fasterxml.jackson.databind.JsonNode) updates.getAllValues().get(0);
        var second = (com.fasterxml.jackson.databind.JsonNode) updates.getAllValues().get(1);
        assertEquals(0, first.path("tools").path("availableTools").size());
        assertEquals("other", second.path("tools").path("availableTools").get(0).asText());
        assertEquals(1, second.path("tools").path("availableTools").size());
        verify(session).setTools(org.mockito.ArgumentMatchers.argThat(
                tools -> tools.size() == 1 && tools.getFirst().name().equals("other")));
    }

    private static Prompt prompt(ToolCallback callback) {
        return new Prompt("find", ToolCallingChatOptions.builder().toolCallbacks(List.of(callback)).build());
    }

    private static ToolCallback tool(String name) {
        ToolCallback callback = mock(ToolCallback.class);
        when(callback.getToolDefinition()).thenReturn(DefaultToolDefinition.builder()
                .name(name)
                .description("test tool")
                .inputSchema("{\"type\":\"object\"}")
                .build());
        return callback;
    }

    private static ToolInvocation invocation(String id, String name, String arguments) throws Exception {
        return new ToolInvocation()
                .setToolCallId(id)
                .setToolName(name)
                .setArguments(JSON.readTree(arguments));
    }

    private static AssistantMessageDeltaEvent messageDelta(String text) {
        AssistantMessageDeltaEvent event = new AssistantMessageDeltaEvent();
        event.setData(AssistantMessageDeltaEventData.builder()
                .messageId("message-1")
                .deltaContent(text)
                .build());
        return event;
    }

    private static AssistantMessageEvent response(String text) {
        AssistantMessageEvent event = new AssistantMessageEvent();
        event.setData(AssistantMessageEventData.builder()
                .messageId("message-1")
                .content(text)
                .build());
        return event;
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(2, TimeUnit.SECONDS);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static AssistantReasoningDeltaEvent reasoningDelta(String text) {
        AssistantReasoningDeltaEvent event = new AssistantReasoningDeltaEvent();
        event.setData(AssistantReasoningDeltaEventData.builder()
                .reasoningId("reasoning-1")
                .deltaContent(text)
                .build());
        return event;
    }

    private static AssistantUsageEvent usage(long input, long output, long reasoning) {
        AssistantUsageEvent event = new AssistantUsageEvent();
        event.setData(AssistantUsageEventData.builder()
                .model("gpt-test")
                .inputTokens(input)
                .outputTokens(output)
                .reasoningTokens(reasoning)
                .build());
        return event;
    }

    private static Fixture fixture(List<ToolInvocation> invocations) {
        return fixture(invocations, List.of(), "");
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Fixture fixture(
            List<ToolInvocation> invocations, List<SessionEvent> events, String terminalText) {
        CopilotRuntimeManager manager = mock(CopilotRuntimeManager.class);
        CopilotSession session = mock(CopilotSession.class);
        AtomicReference<CreateSessionOptions> config = new AtomicReference<>();
        AtomicReference<MessageOptions> messageOptions = new AtomicReference<>();
        AtomicReference<Consumer<SessionEvent>> listener = new AtomicReference<>();
        when(session.on(any(Consumer.class))).thenAnswer(call -> {
            listener.set(call.getArgument(0));
            return (Closeable) () -> {};
        });
        when(manager.createSession(any(CreateSessionOptions.class))).thenAnswer(call -> {
            config.set(call.getArgument(0));
            return CompletableFuture.completedFuture(session);
        });
        when(session.sendAndWait(any(MessageOptions.class))).thenAnswer(call -> {
            messageOptions.set(call.getArgument(0));
            for (ToolInvocation invocation : invocations) {
                var tool = config.get().getTools().getDefinitions().stream()
                        .filter(candidate -> candidate.name().equals("lookup"))
                        .findFirst()
                        .orElseThrow();
                tool.handler().invoke(invocation);
            }
            for (SessionEvent event : events) {
                if (listener.get() != null) {
                    listener.get().accept(event);
                }
            }
            AssistantMessageEvent response = new AssistantMessageEvent();
            response.setData(AssistantMessageEventData.builder()
                    .messageId("message-1")
                    .content(terminalText)
                    .toolRequests(invocations.stream()
                            .map(invocation -> AssistantMessageToolRequest.builder()
                                    .toolCallId(invocation.getToolCallId())
                                    .name(invocation.getToolName())
                                    .arguments(invocation.getArguments())
                                    .build())
                            .toList())
                    .build());
            return CompletableFuture.completedFuture(response);
        });
        return new Fixture(
                new CopilotChatModel(manager, "gpt-test"), session, config, messageOptions, listener);
    }

    private record Fixture(
            CopilotChatModel model,
            CopilotSession session,
            AtomicReference<CreateSessionOptions> sessionConfig,
            AtomicReference<MessageOptions> messageOptions,
            AtomicReference<Consumer<SessionEvent>> listener) {}
}
