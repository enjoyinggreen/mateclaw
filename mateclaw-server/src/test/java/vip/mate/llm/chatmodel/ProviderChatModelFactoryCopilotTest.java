package vip.mate.llm.chatmodel;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.model.ChatModel;
import vip.mate.exception.MateClawException;
import vip.mate.llm.model.ModelConfigEntity;
import vip.mate.llm.model.ModelProtocol;
import vip.mate.llm.model.ModelProviderEntity;
import vip.mate.llm.service.ModelProviderService;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ProviderChatModelFactoryCopilotTest {

    @Mock
    private ModelProviderService modelProviderService;

    @Mock
    private ChatModelBuilder openAiBuilder;

    @Mock
    private ChatModelBuilder copilotBuilder;

    @Test
    @DisplayName("Malformed Copilot provider does not fall back to the OpenAI-compatible builder")
    void malformedCopilotProviderFailsInsteadOfFallingBack() {
        ModelProviderEntity provider = new ModelProviderEntity();
        provider.setProviderId("copilot");
        provider.setChatModel(null);
        when(modelProviderService.getProviderConfig("copilot")).thenReturn(provider);
        when(openAiBuilder.supportedProtocol()).thenReturn(ModelProtocol.OPENAI_COMPATIBLE);

        ProviderChatModelFactory factory = new ProviderChatModelFactory(
                List.of(openAiBuilder), modelProviderService);
        ModelConfigEntity model = new ModelConfigEntity();
        model.setProvider("copilot");

        assertThrows(MateClawException.class, () -> factory.buildFor(model, null));
        verify(openAiBuilder, never()).build(any(), any(), isNull());
    }

    @Test
    @DisplayName("Copilot protocol dispatches to the native builder")
    void copilotProtocolUsesTheNativeBuilder() {
        ModelProviderEntity provider = new ModelProviderEntity();
        provider.setProviderId("copilot");
        provider.setChatModel("CopilotChatModel");
        when(modelProviderService.getProviderConfig("copilot")).thenReturn(provider);
        when(copilotBuilder.supportedProtocol()).thenReturn(ModelProtocol.COPILOT_NATIVE);
        when(openAiBuilder.supportedProtocol()).thenReturn(ModelProtocol.OPENAI_COMPATIBLE);
        ChatModel expected = org.mockito.Mockito.mock(ChatModel.class);
        when(copilotBuilder.build(any(), any(), any())).thenReturn(expected);

        ProviderChatModelFactory factory = new ProviderChatModelFactory(
                List.of(openAiBuilder, copilotBuilder), modelProviderService);
        ModelConfigEntity model = new ModelConfigEntity();
        model.setProvider("copilot");

        org.junit.jupiter.api.Assertions.assertSame(expected, factory.buildFor(model, null));
        verify(copilotBuilder).build(model, provider, null);
        verify(openAiBuilder, never()).build(any(), any(), isNull());
    }
}
