package vip.mate.memory.controller;

import org.junit.jupiter.api.Test;
import vip.mate.agent.AgentService;
import vip.mate.agent.model.AgentEntity;
import vip.mate.exception.MateClawException;
import vip.mate.memory.MemoryProperties;
import vip.mate.memory.scheduler.DreamingScheduler;
import vip.mate.memory.service.*;
import vip.mate.workspace.document.WorkspaceFileService;
import vip.mate.workspace.conversation.ConversationService;
import vip.mate.workspace.conversation.model.ConversationEntity;

import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class MemoryControllerWorkspaceTest {
    @Test
    void manualModelTasksRejectAnAgentFromAnotherWorkspace() {
        var agents = mock(AgentService.class);
        var agent = new AgentEntity();
        agent.setWorkspaceId(9L);
        when(agents.getAgent(7L)).thenReturn(agent);
        var emergence = mock(MemoryEmergenceService.class);
        var summary = mock(MemorySummarizationService.class);
        var consolidation = mock(StructuredMemoryConsolidationService.class);
        var conversations = mock(ConversationService.class);
        var controller = new MemoryController(emergence, summary, mock(MemoryRecallService.class),
                new MemoryProperties(), mock(DreamingScheduler.class), mock(WorkspaceFileService.class),
                consolidation, agents, conversations);
        assertThrows(MateClawException.class, () -> controller.triggerSummarize(7L, "conversation", 10L));
        assertThrows(MateClawException.class, () -> controller.triggerEmergence(7L, 10L));
        assertThrows(MateClawException.class, () -> controller.triggerFocusedDream(7L, Map.of("topic", "test"), 10L));
        assertThrows(MateClawException.class, () -> controller.triggerStructuredConsolidation(7L, 10L));
        var otherConversation = new ConversationEntity();
        otherConversation.setAgentId(7L);
        otherConversation.setWorkspaceId(10L);
        when(conversations.findByConversationId("other")).thenReturn(otherConversation);
        assertThrows(MateClawException.class, () -> controller.triggerSummarize(7L, "other", 9L));
        verifyNoInteractions(emergence, summary, consolidation);
        otherConversation.setWorkspaceId(9L);
        assertEquals(200, controller.triggerSummarize(7L, "other", 9L).getCode());
        verify(summary).analyzeAndUpdateMemory(7L, "other");
    }
}
