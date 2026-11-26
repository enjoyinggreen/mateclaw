package vip.mate.skill.routine;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import vip.mate.agent.AgentGraphBuilder;
import vip.mate.llm.chatmodel.CopilotChatModel;
import vip.mate.llm.service.ModelConfigService;
import vip.mate.skill.routine.model.SkillRoutineCandidateEntity;
import vip.mate.skill.routine.repository.SkillRoutineCandidateMapper;
import vip.mate.tool.builtin.SkillManageTool;
import vip.mate.workspace.conversation.ConversationService;
import vip.mate.workspace.conversation.model.ConversationEntity;
import vip.mate.workspace.conversation.model.MessageEntity;

import java.util.List;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class SkillRoutinePromoterSessionTest {
    @Test
    void promotionUsesCandidateAgentsCopilotSession() {
        var conversations = mock(ConversationService.class);
        var builder = mock(AgentGraphBuilder.class);
        var copilot = mock(CopilotChatModel.class);
        var conversation = new ConversationEntity();
        conversation.setWorkspaceId(9L);
        when(conversations.findByConversationId("conversation")).thenReturn(conversation);
        var message = new MessageEntity();
        message.setRole("user");
        message.setContent("Example task");
        when(conversations.listMessages("conversation")).thenReturn(List.of(message));
        when(builder.buildRuntimeChatModel(any())).thenReturn(copilot);
        lenient().when(copilot.forAgent(7L)).thenReturn(copilot);
        when(copilot.call(any(Prompt.class))).thenReturn(
                new ChatResponse(List.of(new Generation(new AssistantMessage("{}")))));
        var candidate = new SkillRoutineCandidateEntity();
        candidate.setAgentId(7L);
        candidate.setWorkspaceId(9L);
        candidate.setSampleConversations("[\"conversation\"]");
        candidate.setSignature("task");
        var service = new SkillRoutinePromoter(mock(SkillRoutineCandidateMapper.class), conversations,
                mock(SkillManageTool.class), mock(ModelConfigService.class), builder,
                new SkillRoutineProperties(), new ObjectMapper());
        service.promoteCandidate(candidate);
        verify(copilot).forAgent(7L);
    }
}
