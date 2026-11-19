package vip.mate.wiki.service;

import vip.mate.agent.context.ChatOrigin;

import java.util.Set;

public final class WikiRetrievalAccess {
    final ChatOrigin origin;
    final Long requestedAgentId;
    final Long workspaceId;
    final Long userId;
    final Set<String> allowedTools;
    final boolean preview;

    private WikiRetrievalAccess(ChatOrigin origin, Long agentId, Long workspaceId, Long userId,
                                Set<String> allowedTools, boolean preview) {
        this.origin = origin;
        this.requestedAgentId = agentId;
        this.workspaceId = workspaceId;
        this.userId = userId;
        this.allowedTools = allowedTools == null ? null : Set.copyOf(allowedTools);
        this.preview = preview;
    }

    /** Server adapters must supply the trusted turn origin, never tool arguments. */
    public static WikiRetrievalAccess forAgent(ChatOrigin origin, Long requestedAgentId, Set<String> allowedTools) {
        return new WikiRetrievalAccess(origin, requestedAgentId, origin == null ? null : origin.workspaceId(),
                origin == null ? null : origin.requesterUserId(), allowedTools, false);
    }

    /** Server adapters must derive userId from authentication, not a request payload. */
    public static WikiRetrievalAccess forPreview(Long workspaceId, Long userId) {
        return new WikiRetrievalAccess(null, null, workspaceId, userId, null, true);
    }
}
