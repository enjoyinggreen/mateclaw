package vip.mate.agent.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import vip.mate.agent.AgentService;
import vip.mate.agent.model.AgentEntity;
import vip.mate.common.result.R;
import vip.mate.exception.MateClawException;
import vip.mate.llm.chatmodel.CopilotRuntimeManager;
import vip.mate.workspace.core.annotation.RequireWorkspaceRole;

@RestController
@RequestMapping("/api/v1/agents")
@RequiredArgsConstructor
public class CopilotAgentSessionController {
    private final AgentService agentService;
    private final CopilotRuntimeManager runtimeManager;

    @PostMapping("/{id}/copilot-session/renew")
    @RequireWorkspaceRole("member")
    public R<Void> renew(@PathVariable Long id,
            @RequestHeader(value = "X-Workspace-Id", required = false) Long workspaceId) {
        AgentEntity agent = agentService.getAgent(id);
        long requestedWorkspace = workspaceId != null ? workspaceId : 1L;
        if (agent.getWorkspaceId() == null || !agent.getWorkspaceId().equals(requestedWorkspace)) {
            throw new MateClawException("err.common.wrong_workspace", 403, "资源不属于当前工作区");
        }
        return runtimeManager.renewAgentSession(id)
                ? R.ok()
                : R.fail(409, "Copilot session is busy; wait for running and queued requests to finish");
    }
}
