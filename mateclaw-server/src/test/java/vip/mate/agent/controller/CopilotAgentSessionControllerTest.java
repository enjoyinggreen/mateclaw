package vip.mate.agent.controller;

import org.junit.jupiter.api.Test;
import vip.mate.agent.AgentService;
import vip.mate.agent.model.AgentEntity;
import vip.mate.exception.MateClawException;
import vip.mate.llm.chatmodel.CopilotRuntimeManager;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CopilotAgentSessionControllerTest {
    private final AgentService agents = mock(AgentService.class);
    private final CopilotRuntimeManager runtime = mock(CopilotRuntimeManager.class);
    private final CopilotAgentSessionController controller = new CopilotAgentSessionController(agents, runtime);

    @Test
    void renewChecksWorkspaceAndRejectsBusySession() {
        AgentEntity agent = new AgentEntity();
        agent.setWorkspaceId(7L);
        when(agents.getAgent(10L)).thenReturn(agent);
        assertThrows(MateClawException.class, () -> controller.renew(10L, 8L));
        verifyNoInteractions(runtime);
        when(runtime.renewAgentSession(10L)).thenReturn(false);
        assertEquals(409, controller.renew(10L, 7L).getCode());
        when(runtime.renewAgentSession(10L)).thenReturn(true);
        assertEquals(200, controller.renew(10L, 7L).getCode());
    }

    @Test
    void renewRejectsUnscopedAgent() {
        when(agents.getAgent(10L)).thenReturn(new AgentEntity());
        assertThrows(MateClawException.class, () -> controller.renew(10L, 7L));
        verifyNoInteractions(runtime);
    }
}
