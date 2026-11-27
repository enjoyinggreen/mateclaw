package vip.mate.llm.copilot;

import com.microsoft.copilot.CopilotRequestContext;
import com.microsoft.copilot.CopilotRequestHandler;
import com.microsoft.copilot.CopilotWebSocketCloseStatus;
import com.microsoft.copilot.CopilotWebSocketHandler;
import com.microsoft.copilot.CopilotWebSocketHandlerObserver;
import com.microsoft.copilot.CopilotWebSocketMessage;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

public class CopilotRequestHandlerAdapter extends CopilotRequestHandler {
    private final CopilotDiagnosticRecorder recorder;
    private final HttpTransport httpTransport;
    private final WebSocketFactory webSocketFactory;

    public CopilotRequestHandlerAdapter(CopilotDiagnosticRecorder recorder) {
        this(recorder, null, null);
    }

    CopilotRequestHandlerAdapter(
            CopilotDiagnosticRecorder recorder,
            HttpTransport httpTransport,
            WebSocketFactory webSocketFactory) {
        this.recorder = recorder;
        this.httpTransport = httpTransport;
        this.webSocketFactory = webSocketFactory;
    }

    @Override
    protected HttpResponse<InputStream> sendRequest(
            HttpRequest request, CopilotRequestContext context) throws Exception {
        CopilotDiagnosticRecorder.Run run =
                recorder.beginRun(CopilotDiagnosticRecorder.Transport.HTTP, context.sessionId());
        long startNanos = System.nanoTime();
        long requestBytes = request.bodyPublisher()
                .map(HttpRequest.BodyPublisher::contentLength)
                .filter(length -> length > 0)
                .orElse(0L);
        AtomicLong responseBytes = new AtomicLong();
        AtomicBoolean terminal = new AtomicBoolean();
        run.record(
                CopilotDiagnosticRecorder.EventType.REQUEST,
                CopilotDiagnosticRecorder.Status.STARTED,
                requestBytes,
                0,
                0,
                null);
        if (run.captureDetails()) {
            run.recordDetail(CopilotDiagnosticRecorder.EventType.REQUEST_HEADERS, Map.of(
                    "method", request.method(), "url", request.uri().toString(),
                    "headers", request.headers().map()));
            if (request.bodyPublisher().isEmpty()) run.completeExchangeRequest();
            request = new ObservedHttpRequest(request, run);
        }
        registerCancellation(
                context, run, terminal, () -> requestBytes, responseBytes, startNanos);
        HttpResponse<InputStream> response;
        try {
            response = httpTransport == null
                    ? super.sendRequest(request, context)
                    : httpTransport.send(request, context);
        } catch (Exception failure) {
            finish(
                    run,
                    terminal,
                    CopilotDiagnosticRecorder.Status.FAILED,
                    requestBytes,
                    responseBytes.get(),
                    startNanos,
                    failure);
            throw failure;
        }
        long declaredResponseBytes = response.headers()
                .firstValueAsLong("Content-Length")
                .orElse(0L);
        run.record(
                CopilotDiagnosticRecorder.EventType.RESPONSE,
                CopilotDiagnosticRecorder.Status.STARTED,
                requestBytes,
                declaredResponseBytes,
                elapsedMillis(startNanos),
                null);
        if (run.captureDetails()) {
            run.recordDetail(CopilotDiagnosticRecorder.EventType.RESPONSE_HEADERS, Map.of(
                    "statusCode", response.statusCode(), "headers", response.headers().map()));
        }
        InputStream body = response.body();
        if (body == null) {
            finish(
                    run,
                    terminal,
                    response.statusCode() >= 400
                            ? CopilotDiagnosticRecorder.Status.FAILED
                            : CopilotDiagnosticRecorder.Status.SUCCEEDED,
                    requestBytes,
                    0,
                    startNanos,
                    null);
            return response;
        }
        InputStream observedBody = new ObservedInputStream(
                body,
                context,
                run,
                terminal,
                requestBytes,
                responseBytes,
                startNanos,
                response.statusCode() >= 400
                        ? CopilotDiagnosticRecorder.Status.FAILED
                        : CopilotDiagnosticRecorder.Status.SUCCEEDED);
        return new ObservedHttpResponse(response, observedBody);
    }

    @Override
    protected CopilotWebSocketHandler openWebSocket(CopilotRequestContext context) throws Exception {
        CopilotDiagnosticRecorder.Run run =
                recorder.beginRun(CopilotDiagnosticRecorder.Transport.WEBSOCKET, context.sessionId());
        long startNanos = System.nanoTime();
        AtomicLong requestBytes = new AtomicLong();
        AtomicLong responseBytes = new AtomicLong();
        AtomicBoolean terminal = new AtomicBoolean();
        run.record(
                CopilotDiagnosticRecorder.EventType.REQUEST,
                CopilotDiagnosticRecorder.Status.STARTED,
                0,
                0,
                0,
                null);
        if (run.captureDetails()) {
            run.recordDetail(CopilotDiagnosticRecorder.EventType.REQUEST_HEADERS, Map.of(
                    "url", context.url(), "headers", context.headers(),
                    "handshakeResponseHeaders", "handshake_response_headers_unavailable"));
        }
        registerCancellation(
                context, run, terminal, requestBytes::get, responseBytes, startNanos);
        Consumer<CopilotWebSocketMessage> onRequest = message -> {
            recordBody(run, CopilotDiagnosticRecorder.EventType.REQUEST_BODY, message.data(), message.binary());
            long bytes = message.data().length;
            requestBytes.addAndGet(bytes);
            run.record(
                    CopilotDiagnosticRecorder.EventType.REQUEST,
                    CopilotDiagnosticRecorder.Status.STARTED,
                    requestBytes.get(),
                    responseBytes.get(),
                    elapsedMillis(startNanos),
                    null);
        };
        Consumer<CopilotWebSocketMessage> onResponse = message -> {
            recordBody(run, CopilotDiagnosticRecorder.EventType.RESPONSE_BODY, message.data(), message.binary());
            long bytes = message.data().length;
            responseBytes.addAndGet(bytes);
            run.record(
                    CopilotDiagnosticRecorder.EventType.RESPONSE,
                    CopilotDiagnosticRecorder.Status.STARTED,
                    requestBytes.get(),
                    responseBytes.get(),
                    elapsedMillis(startNanos),
                    null);
        };
        Consumer<CopilotWebSocketCloseStatus> onClose = status -> {
            Throwable failure = status.error();
            CopilotDiagnosticRecorder.Status outcome = failure != null
                    ? CopilotDiagnosticRecorder.Status.FAILED
                    : CopilotDiagnosticRecorder.Status.SUCCEEDED;
            finish(
                    run,
                    terminal,
                    outcome,
                    requestBytes.get(),
                    responseBytes.get(),
                    startNanos,
                    failure);
        };
        if (webSocketFactory == null) {
            return new CopilotWebSocketHandlerObserver(context, onRequest, onResponse, onClose);
        }

        CopilotWebSocketHandler delegate;
        try {
            delegate = webSocketFactory.open(context);
            if (delegate == null) {
                throw new IllegalStateException("Copilot websocket factory returned no handler");
            }
        } catch (Exception failure) {
            finish(
                    run,
                    terminal,
                    CopilotDiagnosticRecorder.Status.FAILED,
                    requestBytes.get(),
                    responseBytes.get(),
                    startNanos,
                    failure);
            throw failure;
        }
        return new CopilotWebSocketHandlerObserver(context, delegate, onRequest, onResponse, onClose);
    }

    private static void registerCancellation(
            CopilotRequestContext context,
            CopilotDiagnosticRecorder.Run run,
            AtomicBoolean terminal,
            LongSupplier requestBytes,
            AtomicLong responseBytes,
            long startNanos) {
        CompletableFuture<Void> cancellation = context.cancellation();
        if (cancellation != null) {
            cancellation.whenComplete((ignored, failure) -> {
                if (context.isCancelled()) {
                    finish(
                            run,
                            terminal,
                            CopilotDiagnosticRecorder.Status.CANCELLED,
                            requestBytes.getAsLong(),
                            responseBytes.get(),
                            startNanos,
                            null);
                }
            });
        }
    }

    private static void finish(
            CopilotDiagnosticRecorder.Run run,
            AtomicBoolean terminal,
            CopilotDiagnosticRecorder.Status status,
            long requestBytes,
            long responseBytes,
            long startNanos,
            Throwable failure) {
        if (!terminal.compareAndSet(false, true)) {
            return;
        }
        if (failure != null) {
            run.record(
                    CopilotDiagnosticRecorder.EventType.ERROR,
                    CopilotDiagnosticRecorder.Status.FAILED,
                    requestBytes,
                    responseBytes,
                    elapsedMillis(startNanos),
                    failure);
        } else if (status == CopilotDiagnosticRecorder.Status.CANCELLED) {
            run.record(
                    CopilotDiagnosticRecorder.EventType.CANCELLED,
                    status,
                    requestBytes,
                    responseBytes,
                    elapsedMillis(startNanos),
                    null);
        }
        run.record(
                CopilotDiagnosticRecorder.EventType.TERMINAL,
                status,
                requestBytes,
                responseBytes,
                elapsedMillis(startNanos),
                failure);
    }

    private static long elapsedMillis(long startNanos) {
        return Math.max(0, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private static void recordBody(
            CopilotDiagnosticRecorder.Run run, CopilotDiagnosticRecorder.EventType type,
            byte[] bytes, boolean binary) {
        if (run.captureDetails()) {
            recordBody(run, type, bytes, binary,
                    binary ? null : new String(bytes, StandardCharsets.UTF_8));
        }
    }

    private static void recordBody(
            CopilotDiagnosticRecorder.Run run, CopilotDiagnosticRecorder.EventType type,
            byte[] bytes, boolean binary, String text) {
        var detail = new java.util.LinkedHashMap<String, Object>();
        detail.put("binary", binary);
        detail.put("byteLength", bytes.length);
        if (text != null) {
            detail.put("encoding", "utf-8");
            detail.put("payloadText", text);
        }
        run.recordDetail(type, detail);
    }

    private static final class Utf8Preview {
        private final java.nio.charset.CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        private byte[] pending = new byte[0];

        String decode(byte[] bytes, boolean end) {
            byte[] combined = new byte[pending.length + bytes.length];
            System.arraycopy(pending, 0, combined, 0, pending.length);
            System.arraycopy(bytes, 0, combined, pending.length, bytes.length);
            ByteBuffer input = ByteBuffer.wrap(combined);
            CharBuffer output = CharBuffer.allocate(combined.length + 4);
            decoder.decode(input, output, end);
            pending = new byte[input.remaining()];
            input.get(pending);
            if (end) decoder.flush(output);
            output.flip();
            return output.toString();
        }
    }

    @FunctionalInterface
    interface HttpTransport {
        HttpResponse<InputStream> send(HttpRequest request, CopilotRequestContext context)
                throws Exception;
    }

    @FunctionalInterface
    interface WebSocketFactory {
        CopilotWebSocketHandler open(CopilotRequestContext context) throws Exception;
    }

    private static final class ObservedHttpRequest extends HttpRequest {
        private final HttpRequest delegate;
        private final CopilotDiagnosticRecorder.Run run;

        private ObservedHttpRequest(HttpRequest delegate, CopilotDiagnosticRecorder.Run run) {
            this.delegate = delegate;
            this.run = run;
        }

        @Override public Optional<BodyPublisher> bodyPublisher() {
            return delegate.bodyPublisher().map(body -> new BodyPublisher() {
                @Override public long contentLength() { return body.contentLength(); }
                @Override public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
                    Utf8Preview preview = new Utf8Preview();
                    body.subscribe(new Flow.Subscriber<>() {
                        @Override public void onSubscribe(Flow.Subscription subscription) {
                            subscriber.onSubscribe(subscription);
                        }
                        @Override public void onNext(ByteBuffer buffer) {
                            ByteBuffer copy = buffer.asReadOnlyBuffer();
                            byte[] bytes = new byte[copy.remaining()];
                            copy.get(bytes);
                            recordBody(run, CopilotDiagnosticRecorder.EventType.REQUEST_BODY, bytes, true,
                                    preview.decode(bytes, false));
                            subscriber.onNext(buffer);
                        }
                        @Override public void onError(Throwable error) {
                            finishPreview();
                            subscriber.onError(error);
                        }
                        @Override public void onComplete() {
                            finishPreview();
                            run.completeExchangeRequest();
                            subscriber.onComplete();
                        }
                        private void finishPreview() {
                            String text = preview.decode(new byte[0], true);
                            if (!text.isEmpty()) {
                                run.recordDetail(CopilotDiagnosticRecorder.EventType.REQUEST_BODY,
                                        Map.of("payloadText", text));
                            }
                        }
                    });
                }
            });
        }
        @Override public String method() { return delegate.method(); }
        @Override public Optional<Duration> timeout() { return delegate.timeout(); }
        @Override public boolean expectContinue() { return delegate.expectContinue(); }
        @Override public URI uri() { return delegate.uri(); }
        @Override public Optional<HttpClient.Version> version() { return delegate.version(); }
        @Override public HttpHeaders headers() { return delegate.headers(); }
    }

    private static final class ObservedInputStream extends FilterInputStream {
        private final CopilotRequestContext context;
        private final CopilotDiagnosticRecorder.Run run;
        private final AtomicBoolean terminal;
        private final long requestBytes;
        private final AtomicLong responseBytes;
        private final long startNanos;
        private final CopilotDiagnosticRecorder.Status successStatus;
        private final Utf8Preview preview;
        private boolean previewFinished;
        private boolean eof;

        private ObservedInputStream(
                InputStream delegate,
                CopilotRequestContext context,
                CopilotDiagnosticRecorder.Run run,
                AtomicBoolean terminal,
                long requestBytes,
                AtomicLong responseBytes,
                long startNanos,
                CopilotDiagnosticRecorder.Status successStatus) {
            super(delegate);
            this.context = context;
            this.run = run;
            this.terminal = terminal;
            this.requestBytes = requestBytes;
            this.responseBytes = responseBytes;
            this.startNanos = startNanos;
            this.successStatus = successStatus;
            this.preview = run.captureDetails() ? new Utf8Preview() : null;
        }

        @Override
        public int read() throws IOException {
            try {
                int value = super.read();
                if (value < 0) {
                    eof = true;
                    finishPreview();
                    finish(successStatus, null);
                } else {
                    responseBytes.incrementAndGet();
                    if (preview != null) recordResponseBytes(new byte[]{(byte) value});
                }
                return value;
            } catch (IOException failure) {
                run.incompleteExchangeResponse();
                finishPreview();
                finish(CopilotDiagnosticRecorder.Status.FAILED, failure);
                throw failure;
            }
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            try {
                int count = super.read(bytes, offset, length);
                if (count < 0) {
                    eof = true;
                    finishPreview();
                    finish(successStatus, null);
                } else if (count > 0) {
                    responseBytes.addAndGet(count);
                    if (preview != null) {
                        recordResponseBytes(java.util.Arrays.copyOfRange(bytes, offset, offset + count));
                    }
                }
                return count;
            } catch (IOException failure) {
                run.incompleteExchangeResponse();
                finishPreview();
                finish(CopilotDiagnosticRecorder.Status.FAILED, failure);
                throw failure;
            }
        }

        @Override
        public void close() throws IOException {
            try {
                super.close();
                finishPreview();
                if (!eof) run.incompleteExchangeResponse();
                finish(
                        context.isCancelled()
                                ? CopilotDiagnosticRecorder.Status.CANCELLED
                                : successStatus,
                        null);
            } catch (IOException failure) {
                run.incompleteExchangeResponse();
                finishPreview();
                finish(CopilotDiagnosticRecorder.Status.FAILED, failure);
                throw failure;
            }
        }

        private void recordResponseBytes(byte[] bytes) {
            recordBody(run, CopilotDiagnosticRecorder.EventType.RESPONSE_BODY, bytes, true,
                    preview.decode(bytes, false));
        }

        private void finishPreview() {
            if (preview != null && !previewFinished) {
                previewFinished = true;
                String text = preview.decode(new byte[0], true);
                if (!text.isEmpty()) {
                    run.recordDetail(CopilotDiagnosticRecorder.EventType.RESPONSE_BODY,
                            Map.of("payloadText", text));
                }
            }
        }

        private void finish(CopilotDiagnosticRecorder.Status status, Throwable failure) {
            CopilotRequestHandlerAdapter.finish(
                    run, terminal, status, requestBytes, responseBytes.get(), startNanos, failure);
        }
    }

    private static final class ObservedHttpResponse implements HttpResponse<InputStream> {
        private final HttpResponse<InputStream> delegate;
        private final InputStream body;

        private ObservedHttpResponse(HttpResponse<InputStream> delegate, InputStream body) {
            this.delegate = delegate;
            this.body = body;
        }

        @Override
        public int statusCode() {
            return delegate.statusCode();
        }

        @Override
        public HttpRequest request() {
            return delegate.request();
        }

        @Override
        public Optional<HttpResponse<InputStream>> previousResponse() {
            return delegate.previousResponse();
        }

        @Override
        public HttpHeaders headers() {
            return delegate.headers();
        }

        @Override
        public InputStream body() {
            return body;
        }

        @Override
        public Optional<javax.net.ssl.SSLSession> sslSession() {
            return delegate.sslSession();
        }

        @Override
        public URI uri() {
            return delegate.uri();
        }

        @Override
        public HttpClient.Version version() {
            return delegate.version();
        }
    }
}
