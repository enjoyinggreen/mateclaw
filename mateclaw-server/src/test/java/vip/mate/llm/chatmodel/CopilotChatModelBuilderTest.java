package vip.mate.llm.chatmodel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.microsoft.copilot.CopilotSession;
import com.microsoft.copilot.generated.AssistantMessageEvent;
import com.microsoft.copilot.generated.AssistantMessageEvent.AssistantMessageEventData;
import com.microsoft.copilot.rpc.MessageOptions;
import com.microsoft.copilot.rpc.CreateSessionOptions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.retry.support.RetryTemplate;

class CopilotChatModelBuilderTest {
    @Test
    void selectedModelIdIsPassedToEachFreshRequestSession() {
        CopilotRuntimeManager runtimeManager = mock(CopilotRuntimeManager.class);
        CopilotSession session = mock(CopilotSession.class);
        List<CreateSessionOptions> configs = new ArrayList<>();
        when(runtimeManager.createSession(any(CreateSessionOptions.class))).thenAnswer(invocation -> {
            configs.add(invocation.getArgument(0));
            return CompletableFuture.completedFuture(session);
        });
        AssistantMessageEvent response = new AssistantMessageEvent();
        response.setData(AssistantMessageEventData.builder()
                .messageId("message-1")
                .content("response")
                .build());
        when(session.sendAndWait(any(MessageOptions.class)))
                .thenReturn(CompletableFuture.completedFuture(response));

        CopilotChatModelBuilder builder = new CopilotChatModelBuilder(runtimeManager);
        ChatModel first = builder.build(ModelFixtures.model("gpt-first"), ModelFixtures.provider(), null);
        ChatModel second = builder.build(ModelFixtures.model("gpt-second"), ModelFixtures.provider(), new RetryTemplate());

        assertNotSame(first, second);
        first.call(new Prompt("first request"));
        second.call(new Prompt("second request"));
        assertEquals(List.of("gpt-first", "gpt-second"),
                configs.stream().map(CreateSessionOptions::getModel).toList());
    }

    private static final class ModelFixtures {
        static vip.mate.llm.model.ModelConfigEntity model(String modelName) {
            var model = new vip.mate.llm.model.ModelConfigEntity();
            model.setModelName(modelName);
            return model;
        }

        static vip.mate.llm.model.ModelProviderEntity provider() {
            var provider = new vip.mate.llm.model.ModelProviderEntity();
            provider.setProviderId("copilot");
            provider.setChatModel("CopilotChatModel");
            return provider;
        }
    }
}
