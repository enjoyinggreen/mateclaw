package com.microsoft.copilot;

import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

public final class CopilotWebSocketHandlerObserver extends CopilotWebSocketForwarder {
    private final CopilotWebSocketHandler delegate;
    private final Consumer<CopilotWebSocketMessage> onRequest;
    private final Consumer<CopilotWebSocketMessage> onResponse;
    private final Consumer<CopilotWebSocketCloseStatus> onClose;

    public CopilotWebSocketHandlerObserver(
            CopilotRequestContext context,
            Consumer<CopilotWebSocketMessage> onRequest,
            Consumer<CopilotWebSocketMessage> onResponse,
            Consumer<CopilotWebSocketCloseStatus> onClose) {
        this(context, null, onRequest, onResponse, onClose);
    }

    public CopilotWebSocketHandlerObserver(
            CopilotRequestContext context,
            CopilotWebSocketHandler delegate,
            Consumer<CopilotWebSocketMessage> onRequest,
            Consumer<CopilotWebSocketMessage> onResponse,
            Consumer<CopilotWebSocketCloseStatus> onClose) {
        super(context);
        this.delegate = delegate;
        this.onRequest = onRequest;
        this.onResponse = onResponse;
        this.onClose = onClose;
    }

    @Override
    public void sendRequestMessage(CopilotWebSocketMessage message) throws Exception {
        onRequest.accept(message);
        try {
            if (delegate == null) {
                super.sendRequestMessage(message);
            } else {
                delegate.sendRequestMessage(message);
            }
        } catch (Exception failure) {
            onClose.accept(errorStatus(failure));
            throw failure;
        }
    }

    @Override
    public void sendResponseMessage(CopilotWebSocketMessage message) throws Exception {
        onResponse.accept(message);
        try {
            if (delegate == null) {
                super.sendResponseMessage(message);
            } else {
                delegate.sendResponseMessage(message);
            }
        } catch (Exception failure) {
            onClose.accept(errorStatus(failure));
            throw failure;
        }
    }

    @Override
    public void close(CopilotWebSocketCloseStatus status) throws Exception {
        try {
            if (delegate == null) {
                super.close(status);
            } else {
                delegate.close(status);
            }
        } catch (Exception failure) {
            onClose.accept(errorStatus(failure));
            throw failure;
        }
        onClose.accept(status);
    }

    @Override
    public void close() {
        try {
            close(CopilotWebSocketCloseStatus.NORMAL_CLOSURE);
        } catch (Exception failure) {
            onClose.accept(errorStatus(failure));
        }
    }

    @Override
    void open() throws Exception {
        if (delegate == null) {
            super.open();
        } else {
            delegate.open();
        }
    }

    @Override
    CompletableFuture<CopilotWebSocketCloseStatus> completion() {
        return delegate == null ? super.completion() : delegate.completion();
    }

    @Override
    void suppressCloseOnDispose() {
        if (delegate == null) {
            super.suppressCloseOnDispose();
        } else {
            delegate.suppressCloseOnDispose();
        }
    }

    private static CopilotWebSocketCloseStatus errorStatus(Exception failure) {
        return new CopilotWebSocketCloseStatus(
                "SDK_ERROR", failure.getClass().getSimpleName(), failure);
    }
}
