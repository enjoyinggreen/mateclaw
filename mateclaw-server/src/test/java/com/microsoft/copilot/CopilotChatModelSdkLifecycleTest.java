package com.microsoft.copilot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.copilot.generated.AssistantMessageEvent;
import com.microsoft.copilot.generated.AssistantMessageEvent.AssistantMessageEventData;
import com.microsoft.copilot.rpc.CreateSessionOptions;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import vip.mate.llm.chatmodel.CopilotChatModel;
import vip.mate.llm.chatmodel.CopilotRuntimeManager;

class CopilotChatModelSdkLifecycleTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void completedInferenceDetachesWithoutInterruptingTheSdkCompletionThread(boolean requestFails) throws Exception {
        ObjectMapper json = new ObjectMapper();
        CompletableFuture<JsonNode> reply = new CompletableFuture<>();
        AtomicBoolean interruptedAtDetach = new AtomicBoolean();
        JsonRpcClient rpc = mock(JsonRpcClient.class);
        when(rpc.invoke(anyString(), any(), any())).thenAnswer(invocation -> {
            String method = invocation.getArgument(0);
            if ("session.sendAndWait".equals(method)) {
                return reply;
            }
            if ("session.detach".equals(method)) {
                interruptedAtDetach.set(Thread.currentThread().isInterrupted());
                Class<?> responseType = invocation.getArgument(2);
                return CompletableFuture.completedFuture(json.readValue("{\"success\":true}", responseType));
            }
            throw new AssertionError("Unexpected RPC method: " + method);
        });
        // Use the pinned SDK's real completion scheduler and retirement behavior.
        CopilotSession session = new CopilotSession("lifecycle-test", rpc);
        CopilotRuntimeManager runtime = mock(CopilotRuntimeManager.class);
        when(runtime.createSession(any(CreateSessionOptions.class)))
                .thenReturn(CompletableFuture.completedFuture(session));
        CopilotChatModel model = new CopilotChatModel(runtime, "gpt-test");
        try {
            var result = model.stream(new Prompt(List.of(new UserMessage("hello"))))
                    .last()
                    .toFuture();
            AssistantMessageEvent response = new AssistantMessageEvent();
            response.setData(AssistantMessageEventData.builder()
                    .messageId("assistant-1")
                    .content("Complete answer")
                    .toolRequests(List.of())
                    .build());
            if (requestFails) {
                IOException failure = new IOException("request failed");
                reply.completeExceptionally(failure);
                var error = assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
                assertSame(failure, error.getCause());
            } else {
                reply.complete(json.createObjectNode()
                        .put("messageId", "request-1")
                        .put("aborted", false)
                        .set("response", json.valueToTree(response)));
                var output = result.get(5, TimeUnit.SECONDS);
                assertNotNull(output);
                assertEquals("Complete answer", output.getResult().getOutput().getText());
            }
            assertFalse(interruptedAtDetach.get(), "Session close must not retire its own completion thread");
        } finally {
            session.close();
        }
    }
}
