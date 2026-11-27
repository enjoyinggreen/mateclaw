package com.microsoft.copilot;

import static org.mockito.Mockito.mock;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

public final class CopilotWebSocketTestContext {
    private CopilotWebSocketTestContext() {}

    public static CopilotRequestContext create(String requestId, CompletableFuture<Void> cancellation) {
        return create(requestId, null, cancellation);
    }

    public static CopilotRequestContext create(
            String requestId, String sessionId, CompletableFuture<Void> cancellation) {
        CopilotRequestContext context = new CopilotRequestContext(
                requestId,
                sessionId,
                null,
                null,
                null,
                CopilotRequestTransport.WEBSOCKET,
                null,
                Map.of(),
                cancellation);
        context.setWebSocketResponse(mock(LlmWebSocketResponseBridge.class));
        return context;
    }
}
