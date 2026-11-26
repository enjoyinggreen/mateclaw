package vip.mate.agent.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.copilot.CopilotSession;
import com.microsoft.copilot.generated.AssistantMessageEvent;
import com.microsoft.copilot.generated.AssistantMessageEvent.AssistantMessageEventData;
import com.microsoft.copilot.generated.AssistantMessageToolRequest;
import com.microsoft.copilot.rpc.MessageOptions;
import com.microsoft.copilot.rpc.CreateSessionOptions;
import com.microsoft.copilot.rpc.ToolInvocation;
import java.io.Closeable;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import vip.mate.llm.chatmodel.CopilotChatModel;
import vip.mate.llm.chatmodel.CopilotRuntimeManager;

class CopilotReActAdapterIT {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void toolObservationIsSerializedForTheNextStepWithoutCrossRequestHistory() throws Exception {
        CopilotRuntimeManager manager = mock(CopilotRuntimeManager.class);
        CopilotSession firstSession = session();
        CopilotSession secondSession = session();
        CopilotSession thirdSession = session();
        List<CopilotSession> sessions = List.of(firstSession, secondSession, thirdSession);
        List<CreateSessionOptions> configs = new ArrayList<>();
        List<String> sentPrompts = new ArrayList<>();
        AtomicInteger sessionIndex = new AtomicInteger();
        when(manager.createSession(any(CreateSessionOptions.class))).thenAnswer(invocation -> {
            configs.add(invocation.getArgument(0));
            return CompletableFuture.completedFuture(sessions.get(sessionIndex.getAndIncrement()));
        });

        ToolCallback callback = tool("lookup");
        when(firstSession.sendAndWait(any(MessageOptions.class))).thenAnswer(invocation -> {
            sentPrompts.add(invocation.<MessageOptions>getArgument(0).getPrompt());
            ToolInvocation toolCall = new ToolInvocation()
                    .setToolCallId("call-9")
                    .setToolName("lookup")
                    .setArguments(JSON.readTree("{\"q\":\"weather\"}"));
            configs.getFirst().getTools().getDefinitions().getFirst().handler().invoke(toolCall).join();
            return CompletableFuture.completedFuture(response(
                    "Searching",
                    List.of(AssistantMessageToolRequest.builder()
                            .toolCallId(toolCall.getToolCallId())
                            .name(toolCall.getToolName())
                            .arguments(toolCall.getArguments())
                            .build())));
        });
        stubResponse(secondSession, sentPrompts, "Done");
        stubResponse(thirdSession, sentPrompts, "Fresh request");

        CopilotChatModel model = new CopilotChatModel(manager, "gpt-test");
        Prompt firstPrompt = new Prompt(
                List.of(new SystemMessage("rules"), new UserMessage("lookup")),
                ToolCallingChatOptions.builder().toolCallbacks(List.of(callback)).build());
        AssistantMessage firstOutput = model.stream(firstPrompt)
                .blockLast()
                .getResult()
                .getOutput();

        assertEquals("call-9", firstOutput.getToolCalls().getFirst().id());
        List<Message> continuedMessages = List.of(
                new SystemMessage("rules"),
                new UserMessage("lookup"),
                firstOutput,
                ToolResponseMessage.builder()
                        .responses(List.of(new ToolResponseMessage.ToolResponse(
                                "call-9", "lookup", "found")))
                        .build(),
                new UserMessage("continue"));
        Prompt continuedPrompt = new Prompt(
                continuedMessages,
                ToolCallingChatOptions.builder().toolCallbacks(List.of(callback)).build());
        model.stream(continuedPrompt).blockLast();

        Prompt freshPrompt = new Prompt(
                List.of(new SystemMessage("rules"), new UserMessage("new task")),
                ToolCallingChatOptions.builder().toolCallbacks(List.of(callback)).build());
        model.stream(freshPrompt).blockLast();

        JsonNode continuation = JSON.readTree(sentPrompts.get(1));
        JsonNode observation = continuation.get(2).get("toolResponses").get(0);
        assertEquals("call-9", observation.get("id").asText());
        assertEquals("found", observation.get("response").asText());
        JsonNode fresh = JSON.readTree(sentPrompts.get(2));
        assertEquals("new task", fresh.get(0).get("content").asText());
        assertFalse(fresh.toString().contains("call-9"));
        assertFalse(fresh.toString().contains("found"));
        assertEquals(3, configs.size());
    }

    private static CopilotSession session() {
        CopilotSession session = mock(CopilotSession.class);
        when(session.on(any(Consumer.class))).thenReturn((Closeable) () -> {});
        return session;
    }

    private static ToolCallback tool(String name) {
        ToolCallback callback = mock(ToolCallback.class);
        when(callback.getToolDefinition())
                .thenReturn(DefaultToolDefinition.builder()
                        .name(name)
                        .description("test tool")
                        .inputSchema("{\"type\":\"object\"}")
                        .build());
        return callback;
    }

    private static AssistantMessageEvent response(String content) {
        return response(content, List.of());
    }

    private static AssistantMessageEvent response(
            String content, List<AssistantMessageToolRequest> toolRequests) {
        AssistantMessageEvent event = new AssistantMessageEvent();
        event.setData(AssistantMessageEventData.builder()
                .messageId("message-1")
                .content(content)
                .toolRequests(toolRequests)
                .build());
        return event;
    }

    private static void stubResponse(CopilotSession session, List<String> prompts, String content) {
        when(session.sendAndWait(any(MessageOptions.class))).thenAnswer(invocation -> {
            prompts.add(invocation.<MessageOptions>getArgument(0).getPrompt());
            return CompletableFuture.completedFuture(response(content));
        });
    }
}
