package vip.mate.skill.synthesis;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import vip.mate.agent.AgentGraphBuilder;
import vip.mate.llm.chatmodel.CopilotChatModel;
import vip.mate.llm.service.ModelConfigService;
import vip.mate.skill.runtime.SkillSecurityService;
import vip.mate.skill.service.SkillService;
import vip.mate.skill.workspace.SkillWorkspaceManager;
import vip.mate.workspace.conversation.ConversationService;
import vip.mate.workspace.conversation.model.ConversationEntity;
import vip.mate.workspace.conversation.model.MessageEntity;
import vip.mate.workspace.conversation.repository.MessageMapper;

import java.util.List;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class SkillSynthesisSessionTest {
    private final MessageMapper messages = mock(MessageMapper.class);
    private final ConversationService conversations = mock(ConversationService.class);
    private final AgentGraphBuilder builder = mock(AgentGraphBuilder.class);
    private final CopilotChatModel copilot = mock(CopilotChatModel.class);
    private final SkillSynthesisService service = new SkillSynthesisService(messages, mock(SkillService.class),
            mock(SkillSecurityService.class), mock(SkillWorkspaceManager.class), mock(ModelConfigService.class),
            builder, new SkillSynthesisProperties(), conversations);

    @Test
    void synthesisUsesValidatedConversationAgent() {
        var conversation = new ConversationEntity();
        conversation.setAgentId(7L);
        conversation.setWorkspaceId(9L);
        when(conversations.findByConversationId("conversation")).thenReturn(conversation);
        var message = new MessageEntity();
        message.setRole("user");
        message.setContent("long content ".repeat(20));
        when(messages.selectList(any())).thenReturn(List.of(message));
        when(builder.buildRuntimeChatModel(any(), any())).thenReturn(copilot);
        when(copilot.forAgent(7L)).thenReturn(copilot);
        when(copilot.call(any(Prompt.class))).thenReturn(
                new ChatResponse(List.of(new Generation(new AssistantMessage("")))));
        service.synthesize("conversation", 7L, 9L);
        verify(copilot).forAgent(7L);
    }

    @Test
    void rejectsAnotherWorkspaceOrAgentBeforeLoadingMessages() {
        var conversation = new ConversationEntity();
        conversation.setAgentId(7L);
        conversation.setWorkspaceId(9L);
        when(conversations.findByConversationId("conversation")).thenReturn(conversation);
        service.synthesize("conversation", 8L, 9L);
        service.synthesize("conversation", 7L, 10L);
        verifyNoInteractions(messages, builder);
    }

    @Test
    void unboundConversationUsesIndependentModel() {
        var conversation = new ConversationEntity();
        conversation.setWorkspaceId(9L);
        when(conversations.findByConversationId("conversation")).thenReturn(conversation);
        var message = new MessageEntity();
        message.setRole("user");
        message.setContent("long content ".repeat(20));
        when(messages.selectList(any())).thenReturn(List.of(message));
        when(builder.buildRuntimeChatModel(any(), any())).thenReturn(copilot);
        when(copilot.call(any(Prompt.class))).thenReturn(
                new ChatResponse(List.of(new Generation(new AssistantMessage("")))));
        service.synthesize("conversation", null, 9L);
        verify(copilot).call(any(Prompt.class));
        verify(copilot, never()).forAgent(any());
    }
}
