package vip.mate.llm.chatmodel;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.copilot.CopilotSession;
import com.microsoft.copilot.generated.AssistantMessageEvent;
import com.microsoft.copilot.generated.AssistantMessageDeltaEvent;
import com.microsoft.copilot.generated.AssistantReasoningDeltaEvent;
import com.microsoft.copilot.generated.AssistantUsageEvent;
import com.microsoft.copilot.generated.AssistantUsageEvent.AssistantUsageEventData;
import com.microsoft.copilot.generated.AssistantMessageToolRequest;
import com.microsoft.copilot.generated.SessionEvent;
import com.microsoft.copilot.SystemMessageMode;
import com.microsoft.copilot.rpc.BlobAttachment;
import com.microsoft.copilot.rpc.MessageAttachment;
import com.microsoft.copilot.rpc.MessageOptions;
import com.microsoft.copilot.rpc.CreateSessionOptions;
import com.microsoft.copilot.rpc.SessionEventOptions;
import com.microsoft.copilot.rpc.SessionToolOptions;
import com.microsoft.copilot.rpc.SystemMessageConfig;
import com.microsoft.copilot.rpc.ToolInvocation;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.content.Media;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

public final class CopilotChatModel implements ChatModel {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Logger LOG = LoggerFactory.getLogger(CopilotChatModel.class);
    private static final int MAX_MEDIA_BYTES = 32 * 1024 * 1024;

    private final CopilotRuntimeManager runtimeManager;
    private final String modelName;
    private final Long agentId;

    public CopilotChatModel(CopilotRuntimeManager runtimeManager, String modelName) {
        this(runtimeManager, modelName, null);
    }

    public CopilotChatModel(CopilotRuntimeManager runtimeManager, String modelName, Long agentId) {
        this.runtimeManager = runtimeManager;
        this.modelName = modelName;
        this.agentId = agentId;
    }

    public CopilotChatModel forAgent(Long id) {
        return new CopilotChatModel(runtimeManager, modelName, id);
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        List<ChatResponse> responses = stream(prompt).collectList().block();
        if (responses == null || responses.isEmpty()) {
            throw new IllegalStateException("Copilot completed without a response");
        }
        StringBuilder text = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        List<AssistantMessage.ToolCall> toolCalls = new ArrayList<>();
        for (ChatResponse response : responses) {
            AssistantMessage output = response.getResult().getOutput();
            if (output.getText() != null) {
                text.append(output.getText());
            }
            Object reasoningDelta = output.getMetadata().get("reasoningContent");
            if (reasoningDelta instanceof String value) {
                reasoning.append(value);
            }
            toolCalls.addAll(output.getToolCalls());
        }
        Map<String, Object> metadata =
                reasoning.isEmpty() ? Map.of() : Map.of("reasoningContent", reasoning.toString());
        AssistantMessage output = AssistantMessage.builder()
                .content(text.toString())
                .properties(metadata)
                .toolCalls(toolCalls)
                .build();
        return new ChatResponse(List.of(new Generation(output)), responses.getLast().getMetadata());
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        if (agentId != null) {
            return Flux.create(sink -> new SharedRequest(prompt, sink).start());
        }
        return Flux.create(rawSink -> {
            FluxSink<ChatResponse> sink = rawSink;
            ToolCallCapture capture = new ToolCallCapture();
            StreamState state = new StreamState();
            AtomicBoolean terminal = new AtomicBoolean();
            AtomicReference<CopilotSession> activeSession = new AtomicReference<>();
            AtomicReference<Closeable> subscription = new AtomicReference<>();
            Object lifecycleLock = new Object();
            sink.onCancel(() -> {
                CopilotSession session;
                Closeable eventSubscription;
                synchronized (lifecycleLock) {
                    if (!terminal.compareAndSet(false, true)) {
                        return;
                    }
                    state.cancel();
                    session = activeSession.get();
                    eventSubscription = subscription.get();
                }
                if (session != null) {
                    abortAndClose(session, eventSubscription);
                }
            });
            try {
                List<com.microsoft.copilot.rpc.ToolDefinition> tools = createTools(prompt, capture);
                CreateSessionOptions config =
                        new CreateSessionOptions().setModel(modelName)
                                .setEvents(new SessionEventOptions().setStreaming(true))
                                .setTools(new SessionToolOptions().setDefinitions(tools));
                String systemMessage = systemMessage(prompt);
                if (!systemMessage.isBlank()) {
                    config.setSystemMessage(new SystemMessageConfig()
                            .setMode(SystemMessageMode.REPLACE)
                            .setContent(systemMessage));
                }
                List<MessageAttachment> attachments = createAttachments(prompt);
                CompletableFuture<CopilotSession> creatingSession = runtimeManager.createSession(config);
                if (creatingSession == null) {
                    throw new IllegalStateException("Copilot runtime returned no session future");
                }
                creatingSession.whenComplete((session, creationFailure) -> {
                    if (creationFailure != null) {
                        if (terminal.compareAndSet(false, true)) {
                            sink.error(unwrap(creationFailure));
                        }
                        return;
                    }
                    if (session == null) {
                        if (terminal.compareAndSet(false, true)) {
                            sink.error(new IllegalStateException("Copilot runtime returned no session"));
                        }
                        return;
                    }
                    if (startStreamingRequest(
                            session,
                            prompt,
                            capture,
                            attachments,
                            state,
                            sink,
                            terminal,
                            activeSession,
                            subscription,
                            lifecycleLock)) {
                        abortAndClose(session, null);
                    }
                });
            } catch (Throwable failure) {
                if (terminal.compareAndSet(false, true)) {
                    sink.error(unwrap(failure));
                }
            }
        });
    }

    private final class SharedRequest {
        private final Prompt prompt;
        private final FluxSink<ChatResponse> sink;
        private final ToolCallCapture capture = new ToolCallCapture();
        private final StreamState streamState = new StreamState();
        private final Object lock = new Object();
        private CompletableFuture<CopilotRuntimeManager.AgentSessionLease> waiting;
        private CopilotRuntimeManager.AgentSessionLease lease;
        private Closeable subscription;
        private boolean cancelled;
        private boolean sent;
        private boolean finished;
        private List<Map<String, Object>> messages;
        private List<Map<String, Object>> comparisonMessages;

        SharedRequest(Prompt prompt, FluxSink<ChatResponse> sink) {
            this.prompt = prompt;
            this.sink = sink;
        }

        void start() {
            sink.onCancel(this::cancel);
            try {
                var tools = createTools(prompt, capture);
                var config = new CreateSessionOptions().setModel(modelName)
                        .setEvents(new SessionEventOptions().setStreaming(true))
                        .setTools(new SessionToolOptions().setDefinitions(tools));
                String system = systemMessage(prompt);
                if (!system.isBlank()) {
                    config.setSystemMessage(new SystemMessageConfig()
                            .setMode(SystemMessageMode.REPLACE).setContent(system));
                }
                synchronized (lock) {
                    if (cancelled) return;
                    waiting = runtimeManager.acquireAgentSession(agentId, config);
                }
                waiting.whenCompleteAsync((acquired, failure) -> {
                    if (failure != null) {
                        finish(unwrap(failure), null);
                        return;
                    }
                    synchronized (lock) {
                        lease = acquired;
                        if (cancelled) {
                            finish(null, null);
                            return;
                        }
                    }
                    configure(acquired, tools).whenCompleteAsync((ignored, updateFailure) -> {
                        if (updateFailure != null) {
                            finish(unwrap(updateFailure), null);
                        } else {
                            send(system);
                        }
                    }, Thread::startVirtualThread);
                }, Thread::startVirtualThread);
            } catch (Throwable failure) {
                finish(unwrap(failure), null);
            }
        }

        private CompletableFuture<Void> configure(CopilotRuntimeManager.AgentSessionLease current,
                List<com.microsoft.copilot.rpc.ToolDefinition> tools) {
            CopilotSession session = current.session();
            CompletableFuture<Void> ready = CompletableFuture.completedFuture(null);
            if (!java.util.Objects.equals(current.model(), modelName)) {
                ready = ready.thenCompose(ignored -> session.setModel(modelName))
                        .thenRun(() -> current.model(modelName));
            }
            if (!current.fresh() && (current.hasTools() || !tools.isEmpty())) {
                ready = ready.thenCompose(ignored -> updateAllowedTools(session, List.of()))
                        .thenCompose(ignored -> session.setTools(tools))
                        .thenCompose(ignored -> updateAllowedTools(session, tools.stream()
                                .map(com.microsoft.copilot.rpc.ToolDefinition::name).toList()))
                        .thenRun(() -> current.hasTools(!tools.isEmpty()));
            }
            return ready;
        }

        private CompletableFuture<Void> updateAllowedTools(CopilotSession session, List<String> names) {
            var options = com.microsoft.copilot.generated.rpc.SessionUpdateToolOptions.builder()
                    .availableTools(names).build();
            var params = com.microsoft.copilot.generated.rpc.SessionOptionsUpdateParams.builder()
                    .sessionId(session.getSessionId()).tools(options).build();
            return session.getRpc().options.update(params).thenApply(result -> {
                if (result == null || !Boolean.TRUE.equals(result.success())) {
                    throw new IllegalStateException("Copilot session tool allowlist update failed");
                }
                return null;
            });
        }

        private void send(String system) {
            try {
                CompletableFuture<AssistantMessageEvent> response;
                synchronized (lock) {
                    if (cancelled) {
                        finish(null, null);
                        return;
                    }
                    messages = JSON.readValue(serializePrompt(prompt), new TypeReference<>() {});
                    comparisonMessages = messagesWithMediaFingerprints(prompt, messages);
                    int prefix = commonPrefix(lease.messages(), comparisonMessages);
                    List<Map<String, Object>> delta = new ArrayList<>(messages.subList(prefix, messages.size()));
                    if (!java.util.Objects.equals(lease.systemMessage(), system)) {
                        delta.add(0, Map.of("role", "system", "content", system));
                    }
                    List<Message> remaining = prompt.getInstructions().stream()
                            .filter(message -> !(message instanceof SystemMessage)).skip(prefix).toList();
                    var attachments = createAttachments(new Prompt(remaining));
                    subscription = lease.session().on(event -> streamState.onEvent(event, sink));
                    response = lease.session().sendAndWait(new MessageOptions()
                            .setPrompt(JSON.writeValueAsString(delta)).setAttachments(attachments));
                    if (response == null) throw new IllegalStateException("Copilot session returned no response future");
                    sent = true;
                }
                response.whenCompleteAsync((event, failure) -> {
                    if (failure != null) {
                        finish(unwrap(failure), null);
                        return;
                    }
                    try {
                        var calls = capture.calls(event == null || event.getData() == null
                                ? null : event.getData().toolRequests());
                        ChatResponse output = streamState.terminalResponse(event, calls, modelName);
                        synchronized (lock) {
                            if (!cancelled) {
                                lease.systemMessage(system);
                                var history = new ArrayList<>(comparisonMessages);
                                var assistant = new LinkedHashMap<String, Object>();
                                assistant.put("role", "assistant");
                                assistant.put("content", event.getData().content() == null ? "" : event.getData().content());
                                if (!calls.isEmpty()) {
                                    assistant.put("toolCalls", calls.stream().map(call -> Map.of(
                                            "id", call.id(), "type", call.type(), "name", call.name(),
                                            "arguments", call.arguments())).toList());
                                }
                                history.add(assistant);
                                lease.messages(history);
                            }
                        }
                        finish(null, output);
                    } catch (Throwable responseFailure) {
                        finish(unwrap(responseFailure), null);
                    }
                }, Thread::startVirtualThread);
            } catch (Throwable failure) {
                finish(unwrap(failure), null);
            }
        }

        private void cancel() {
            CopilotSession session = null;
            synchronized (lock) {
                if (finished) return;
                cancelled = true;
                streamState.cancel();
                if (lease == null && waiting != null) waiting.cancel(false);
                if (lease != null && sent) session = lease.session();
            }
            if (session != null) {
                try {
                    CompletableFuture<Void> abort = session.abort();
                    if (abort == null) throw new IllegalStateException("Copilot abort returned no future");
                    abort.whenComplete((ignored, failure) -> {
                        if (failure != null) abortFailed(unwrap(failure));
                    });
                } catch (Throwable failure) {
                    abortFailed(unwrap(failure));
                }
            }
        }

        private void abortFailed(Throwable failure) {
            synchronized (lock) {
                if (finished) return;
                if (lease != null) lease.poison(failure);
                finish(failure, null);
            }
        }

        private void finish(Throwable failure, ChatResponse result) {
            synchronized (lock) {
                if (finished) return;
                finished = true;
                if (subscription != null) {
                    try {
                        subscription.close();
                    } catch (IOException closeFailure) {
                        if (failure == null) failure = closeFailure;
                        else failure.addSuppressed(closeFailure);
                    }
                }
                if (lease != null) {
                    if (failure != null && !cancelled) lease.messages(List.of());
                    lease.close();
                }
                if (cancelled) return;
            }
            if (failure != null) sink.error(failure);
            else if (result != null) {
                sink.next(result);
                sink.complete();
            }
        }
    }

    private static int commonPrefix(List<Map<String, Object>> previous, List<Map<String, Object>> current) {
        if (previous.size() > current.size()) return 0;
        for (int i = 0; i < previous.size(); i++) {
            if (!previous.get(i).equals(current.get(i))) return 0;
        }
        return previous.size();
    }

    private static List<Map<String, Object>> messagesWithMediaFingerprints(
            Prompt prompt, List<Map<String, Object>> messages) throws IOException {
        List<Map<String, Object>> result = new ArrayList<>(messages);
        int index = 0;
        for (Message message : prompt.getInstructions()) {
            if (message instanceof SystemMessage) continue;
            if (message instanceof UserMessage user && user.getMedia() != null && !user.getMedia().isEmpty()) {
                var fingerprinted = new LinkedHashMap<>(messages.get(index));
                List<Map<String, String>> media = new ArrayList<>();
                for (Media item : user.getMedia()) {
                    if (item == null || item.getMimeType() == null) {
                        throw new IllegalArgumentException("Copilot media attachment is missing its MIME type");
                    }
                    try {
                        byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(mediaBytes(item));
                        media.add(Map.of("mime", item.getMimeType().toString(),
                                "name", item.getName() == null ? "" : item.getName(),
                                "digest", java.util.HexFormat.of().formatHex(digest)));
                    } catch (java.security.NoSuchAlgorithmException e) {
                        throw new IllegalStateException("SHA-256 is unavailable", e);
                    }
                }
                fingerprinted.put("_media", media);
                result.set(index, fingerprinted);
            }
            index++;
        }
        return result;
    }

    private boolean startStreamingRequest(
            CopilotSession session,
            Prompt prompt,
            ToolCallCapture capture,
            List<MessageAttachment> attachments,
            StreamState state,
            FluxSink<ChatResponse> sink,
            AtomicBoolean terminal,
            AtomicReference<CopilotSession> activeSession,
            AtomicReference<Closeable> subscription,
            Object lifecycleLock) {
        CompletableFuture<AssistantMessageEvent> response;
        try {
            synchronized (lifecycleLock) {
                if (terminal.get()) {
                    return true;
                }
                activeSession.set(session);
                subscription.set(session.on(event -> state.onEvent(event, sink)));
                response = session.sendAndWait(
                        new MessageOptions()
                                .setPrompt(serializePrompt(prompt))
                                .setAttachments(attachments));
                if (response == null) {
                    throw new IllegalStateException("Copilot session returned no response future");
                }
            }
        } catch (Throwable failure) {
            Throwable closeFailure;
            boolean ownsTermination;
            synchronized (lifecycleLock) {
                ownsTermination = terminal.compareAndSet(false, true);
                closeFailure = ownsTermination
                        ? closeResources(session, subscription.get())
                        : null;
            }
            if (!ownsTermination) {
                return false;
            }
            Throwable requestFailure = unwrap(failure);
            if (closeFailure != null) {
                requestFailure.addSuppressed(closeFailure);
            }
            sink.error(requestFailure);
            return false;
        }
        // SDK completion runs on the session scheduler, which close() shuts down and interrupts.
        response.whenCompleteAsync((event, failure) -> {
            if (!terminal.compareAndSet(false, true)) {
                return;
            }
            Throwable requestFailure = failure == null ? null : unwrap(failure);
            Throwable closeFailure = closeResources(session, subscription.get());
            if (requestFailure != null) {
                if (closeFailure != null) {
                    requestFailure.addSuppressed(closeFailure);
                }
                sink.error(requestFailure);
                return;
            }
            if (closeFailure != null) {
                sink.error(closeFailure);
                return;
            }
            try {
                List<AssistantMessage.ToolCall> calls = capture.calls(
                        event == null || event.getData() == null
                                ? null
                                : event.getData().toolRequests());
                sink.next(state.terminalResponse(event, calls, modelName));
                sink.complete();
            } catch (Throwable responseFailure) {
                sink.error(responseFailure);
            }
        }, Thread::startVirtualThread);
        return false;
    }

    private static void abortAndClose(CopilotSession session, Closeable subscription) {
        try {
            CompletableFuture<Void> abort = session.abort();
            if (abort == null) {
                LOG.warn("Copilot session abort returned no future");
            } else {
                abort.whenComplete((ignored, failure) -> {
                    if (failure != null) {
                        LOG.warn(
                                "Copilot session abort failed: {}",
                                unwrap(failure).getClass().getSimpleName());
                    }
                });
            }
        } catch (Throwable failure) {
            LOG.warn(
                    "Copilot session abort failed: {}",
                    unwrap(failure).getClass().getSimpleName());
        }
        logCleanupFailure(closeResources(session, subscription));
    }

    private static String serializePrompt(Prompt prompt) {
        List<Map<String, Object>> messages = new ArrayList<>();
        for (Message message : prompt.getInstructions()) {
            if (message instanceof SystemMessage) {
                continue;
            }
            Map<String, Object> encoded = new LinkedHashMap<>();
            encoded.put("role", message.getMessageType().getValue());
            encoded.put("content", message.getText());
            if (message instanceof AssistantMessage assistant && !assistant.getToolCalls().isEmpty()) {
                encoded.put(
                        "toolCalls",
                        assistant.getToolCalls().stream()
                                .map(call -> Map.of(
                                        "id", call.id(),
                                        "type", call.type(),
                                        "name", call.name(),
                                        "arguments", call.arguments()))
                                .toList());
            }
            if (message instanceof ToolResponseMessage toolResponse) {
                encoded.put(
                        "toolResponses",
                        toolResponse.getResponses().stream()
                                .map(response -> Map.of(
                                        "id", response.id(),
                                        "name", response.name(),
                                        "response", response.responseData()))
                                .toList());
            }
            messages.add(encoded);
        }
        try {
            return JSON.writeValueAsString(messages);
        } catch (Exception error) {
            throw new IllegalArgumentException("Unable to serialize Copilot prompt messages", error);
        }
    }

    private static String systemMessage(Prompt prompt) {
        List<String> contents = new ArrayList<>();
        for (Message message : prompt.getInstructions()) {
            if (message instanceof SystemMessage && message.getText() != null
                    && !message.getText().isBlank()) {
                contents.add(message.getText());
            }
        }
        return String.join("\n\n", contents);
    }

    private static List<MessageAttachment> createAttachments(Prompt prompt) throws IOException {
        List<MessageAttachment> attachments = new ArrayList<>();
        int index = 0;
        for (Message message : prompt.getInstructions()) {
            if (!(message instanceof UserMessage user) || user.getMedia() == null) {
                continue;
            }
            for (Media media : user.getMedia()) {
                if (media == null || media.getMimeType() == null) {
                    throw new IllegalArgumentException("Copilot media attachment is missing its MIME type");
                }
                byte[] data = mediaBytes(media);
                String mimeType = media.getMimeType().toString();
                String displayName = media.getName();
                if (displayName == null || displayName.isBlank()) {
                    displayName = "attachment-" + (++index);
                } else {
                    index++;
                }
                attachments.add(new BlobAttachment()
                        .setData(Base64.getEncoder().encodeToString(data))
                        .setMimeType(mimeType)
                        .setDisplayName(displayName));
            }
        }
        return List.copyOf(attachments);
    }

    private static byte[] mediaBytes(Media media) throws IOException {
        Object data = media.getData();
        byte[] bytes;
        if (data instanceof byte[] raw) {
            bytes = raw;
        } else if (data instanceof String encoded) {
            int comma = encoded.indexOf(',');
            String header = comma < 0 ? "" : encoded.substring(0, comma);
            if (!header.startsWith("data:")
                    || !header.toLowerCase(java.util.Locale.ROOT).endsWith(";base64")
                    || !header.substring("data:".length(), header.length() - ";base64".length())
                            .equalsIgnoreCase(media.getMimeType().toString())) {
                throw new IllegalArgumentException(
                        "Copilot media must be local bytes or a matching base64 data URI");
            }
            try {
                bytes = Base64.getDecoder().decode(encoded.substring(comma + 1));
            } catch (IllegalArgumentException failure) {
                throw new IllegalArgumentException("Copilot media data URI is not valid base64", failure);
            }
        } else if (data instanceof Resource resource
                && (resource instanceof ByteArrayResource || resource instanceof FileSystemResource)) {
            try (InputStream input = resource.getInputStream()) {
                bytes = input.readNBytes(MAX_MEDIA_BYTES + 1);
            }
        } else {
            throw new IllegalArgumentException(
                    "Copilot media must be provided as bytes, a data URI, or a local resource");
        }
        if (bytes.length == 0 || bytes.length > MAX_MEDIA_BYTES) {
            throw new IllegalArgumentException("Copilot media attachment must be between 1 byte and 32 MiB");
        }
        return bytes;
    }

    private static List<com.microsoft.copilot.rpc.ToolDefinition> createTools(
            Prompt prompt, ToolCallCapture capture) {
        if (!(prompt.getOptions() instanceof ToolCallingChatOptions options)
                || options.getToolCallbacks() == null) {
            return List.of();
        }
        List<com.microsoft.copilot.rpc.ToolDefinition> tools = new ArrayList<>();
        for (ToolCallback callback : options.getToolCallbacks()) {
            ToolDefinition definition = callback.getToolDefinition();
            Map<String, Object> schema;
            try {
                schema = JSON.readValue(definition.inputSchema(), new TypeReference<>() {});
            } catch (Exception error) {
                throw new IllegalArgumentException(
                        "Invalid input schema for Copilot tool " + definition.name(), error);
            }
            tools.add(
                    com.microsoft.copilot.rpc.ToolDefinition.create(
                                    definition.name(),
                                    definition.description(),
                                    schema,
                                    invocation -> capture.capture(definition.name(), invocation))
                            .skipPermission(true)
                            .isTerminal(true));
        }
        return List.copyOf(tools);
    }

    private static Throwable unwrap(Throwable failure) {
        Throwable result = failure;
        while ((result instanceof CompletionException || result instanceof ExecutionException)
                && result.getCause() != null) {
            result = result.getCause();
        }
        return result;
    }

    private static Throwable closeResources(CopilotSession session, Closeable subscription) {
        Throwable failure = null;
        if (subscription != null) {
            try {
                subscription.close();
            } catch (IOException closeError) {
                failure = closeError;
            }
        }
        try {
            session.close();
        } catch (Throwable closeError) {
            if (failure == null) {
                failure = closeError;
            } else {
                failure.addSuppressed(closeError);
            }
        }
        return failure;
    }

    private static void logCleanupFailure(Throwable failure) {
        if (failure != null) {
            LOG.warn("Copilot session cleanup failed: {}", failure.getClass().getSimpleName());
        }
    }

    private static ChatResponse response(
            AssistantMessage message, String modelName, AssistantUsageEventData usage) {
        ChatResponseMetadata.Builder metadata = ChatResponseMetadata.builder();
        if (modelName != null) {
            metadata.model(modelName);
        }
        if (usage != null) {
            Integer inputTokens = tokenCount(usage.inputTokens());
            Integer outputTokens = tokenCount(usage.outputTokens());
            metadata.usage(new DefaultUsage(inputTokens, outputTokens));
            if (usage.reasoningTokens() != null) {
                metadata.metadata(Map.of("reasoningTokens", usage.reasoningTokens()));
            }
        }
        return new ChatResponse(List.of(new Generation(message)), metadata.build());
    }

    private static Integer tokenCount(Long count) {
        return count == null ? null : Math.toIntExact(count);
    }

    private static final class StreamState {
        private final AtomicBoolean terminal = new AtomicBoolean();
        private final StringBuilder text = new StringBuilder();
        private final StringBuilder reasoning = new StringBuilder();
        private final AtomicReference<AssistantUsageEventData> usage = new AtomicReference<>();

        synchronized void onEvent(SessionEvent event, FluxSink<ChatResponse> sink) {
            if (terminal.get()) {
                return;
            }
            if (event instanceof AssistantMessageDeltaEvent delta
                    && delta.getData() != null
                    && delta.getData().deltaContent() != null
                    && !delta.getData().deltaContent().isEmpty()) {
                String content = delta.getData().deltaContent();
                text.append(content);
                sink.next(response(AssistantMessage.builder().content(content).build(), null, null));
            } else if (event instanceof AssistantReasoningDeltaEvent delta
                    && delta.getData() != null
                    && delta.getData().deltaContent() != null
                    && !delta.getData().deltaContent().isEmpty()) {
                String content = delta.getData().deltaContent();
                reasoning.append(content);
                sink.next(response(
                        AssistantMessage.builder()
                                .content("")
                                .properties(Map.of("reasoningContent", content))
                                .build(),
                        null,
                        null));
            } else if (event instanceof AssistantUsageEvent usageEvent
                    && usageEvent.getData() != null) {
                usage.set(usageEvent.getData());
            }
        }

        synchronized ChatResponse terminalResponse(
                AssistantMessageEvent event, List<AssistantMessage.ToolCall> toolCalls, String modelName) {
            terminal.set(true);
            if (event == null || event.getData() == null) {
                throw new IllegalStateException("Copilot completed without terminal assistant message data");
            }
            String finalText = event.getData().content() == null ? "" : event.getData().content();
            String content = text.isEmpty() ? finalText : "";
            Map<String, Object> properties = new LinkedHashMap<>();
            if (reasoning.isEmpty()
                    && event != null
                    && event.getData() != null
                    && event.getData().reasoningText() != null
                    && !event.getData().reasoningText().isEmpty()) {
                properties.put("reasoningContent", event.getData().reasoningText());
            }
            AssistantMessage message = AssistantMessage.builder()
                    .content(content)
                    .properties(properties)
                    .toolCalls(toolCalls)
                    .build();
            return response(message, modelName, usage.get());
        }

        void cancel() {
            terminal.set(true);
        }
    }

    private static final class ToolCallCapture {
        private final List<AssistantMessage.ToolCall> calls = new ArrayList<>();
        private final Set<String> ids = new HashSet<>();
        private Throwable failure;

        synchronized CompletableFuture<Object> capture(String registeredName, ToolInvocation invocation) {
            if (invocation == null) {
                return reject(new IllegalArgumentException("Copilot returned an empty tool invocation"));
            }
            String id = invocation.getToolCallId();
            String name = invocation.getToolName();
            Map<String, Object> arguments = invocation.getArguments();
            if (id == null || id.isBlank()) {
                return reject(new IllegalArgumentException("Copilot returned a tool call without an ID"));
            }
            if (!registeredName.equals(name)) {
                return reject(new IllegalArgumentException("Copilot returned an unknown tool name: " + name));
            }
            if (!ids.add(id)) {
                return reject(new IllegalArgumentException("Copilot returned a duplicate tool call ID: " + id));
            }
            JsonNode jsonArguments = JSON.valueToTree(arguments);
            if (arguments == null || !jsonArguments.isObject()) {
                ids.remove(id);
                return reject(new IllegalArgumentException(
                        "Copilot returned malformed arguments for tool " + name));
            }
            try {
                calls.add(new AssistantMessage.ToolCall(
                        id, "function", name, JSON.writeValueAsString(jsonArguments)));
            } catch (Exception error) {
                ids.remove(id);
                return reject(error);
            }
            return CompletableFuture.completedFuture(Map.of("captured", true));
        }

        private CompletableFuture<Object> reject(Throwable error) {
            if (failure == null) {
                failure = error;
            }
            return CompletableFuture.failedFuture(error);
        }

        synchronized List<AssistantMessage.ToolCall> calls(
                List<AssistantMessageToolRequest> terminalRequests) {
            if (failure != null) {
                throw new IllegalStateException("Copilot tool call capture failed", failure);
            }
            List<AssistantMessageToolRequest> requests =
                    terminalRequests == null ? List.of() : terminalRequests;
            if (requests.size() != calls.size()) {
                throw new IllegalStateException(
                        "Copilot terminal tool request count does not match captured calls");
            }
            Map<String, AssistantMessage.ToolCall> callsById = new LinkedHashMap<>();
            for (AssistantMessage.ToolCall call : calls) {
                callsById.put(call.id(), call);
            }
            List<AssistantMessage.ToolCall> ordered = new ArrayList<>(requests.size());
            Set<String> terminalIds = new HashSet<>();
            for (AssistantMessageToolRequest request : requests) {
                String id = request.toolCallId();
                AssistantMessage.ToolCall call = callsById.get(id);
                if (id == null || !terminalIds.add(id) || call == null
                        || !call.name().equals(request.name())
                        || !sameArguments(call.arguments(), request.arguments())) {
                    throw new IllegalStateException(
                            "Copilot terminal tool requests do not match captured calls");
                }
                ordered.add(call);
            }
            return List.copyOf(ordered);
        }

        private static boolean sameArguments(String captured, Object terminal) {
            try {
                JsonNode capturedJson = JSON.readTree(captured);
                JsonNode terminalJson = JSON.valueToTree(terminal);
                return terminalJson.isObject() && capturedJson.equals(terminalJson);
            } catch (IOException error) {
                return false;
            }
        }
    }
}
