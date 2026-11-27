package vip.mate.llm.copilot;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.copilot.CopilotRequestContext;
import com.microsoft.copilot.CopilotRequestHandler;
import com.microsoft.copilot.CopilotWebSocketHandler;
import com.microsoft.copilot.CopilotWebSocketMessage;
import com.microsoft.copilot.CopilotWebSocketTestContext;
import com.microsoft.copilot.CopilotWebSocketCloseStatus;
import com.microsoft.copilot.CopilotWebSocketForwarder;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class CopilotRequestHandlerAdapterTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void observesHttpWithoutReadingRequestOrResponseAheadOfTheCaller() throws Exception {
        CopilotDiagnosticRecorder recorder = recorder();
        CopilotRequestContext context = context(false);
        AtomicInteger requestBodySubscriptions = new AtomicInteger();
        HttpRequest.BodyPublisher body = new HttpRequest.BodyPublisher() {
            @Override
            public long contentLength() {
                return 4;
            }

            @Override
            public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
                requestBodySubscriptions.incrementAndGet();
                throw new AssertionError("diagnostics must not subscribe to the request body");
            }
        };
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://example.test/inference"))
                .header("Authorization", "Bearer default-must-hide")
                .POST(body)
                .build();
        byte[] responseBytes = "response payload".getBytes(StandardCharsets.UTF_8);
        CountingInputStream responseBody = new CountingInputStream(responseBytes);
        HttpResponse<InputStream> upstream = httpResponse(request, responseBody);
        TestAdapter adapter = new TestAdapter(
                recorder,
                (ignoredRequest, ignoredContext) -> upstream,
                ignoredContext -> mock(CopilotWebSocketHandler.class));

        HttpResponse<InputStream> observed = adapter.send(request, context);

        assertEquals(0, requestBodySubscriptions.get());
        assertEquals(0, responseBody.readCount());
        assertEquals(200, observed.statusCode());
        assertArrayEquals(responseBytes, observed.body().readAllBytes());
        assertEquals(responseBytes.length, responseBody.readCount());
        List<JsonNode> records = records();
        assertEquals(List.of("REQUEST", "RESPONSE", "TERMINAL"),
                records.stream().map(node -> node.get("eventType").asText()).toList());
        assertTrue(records.stream().allMatch(node ->
                node.get("runId").asText().equals(records.getFirst().get("runId").asText())));
        assertEquals("SUCCEEDED", records.getLast().get("status").asText());
        assertFalse(Files.readString(diagnosticFile()).contains("default-must-hide"));
    }

    @Test
    void forwardsWebSocketMessagesUnchangedAndCorrelatesTerminalStatus() throws Exception {
        CopilotDiagnosticRecorder recorder = recorder();
        CopilotRequestContext context = context(false);
        List<CopilotWebSocketMessage> forwarded = new ArrayList<>();
        CopilotWebSocketHandler delegate = new CopilotWebSocketHandler(context) {
            @Override
            public void sendRequestMessage(CopilotWebSocketMessage message) {
                forwarded.add(message);
            }

            @Override
            public void sendResponseMessage(CopilotWebSocketMessage message) {
                forwarded.add(message);
            }

            @Override
            public void close(CopilotWebSocketCloseStatus status) {}
        };
        TestAdapter adapter = new TestAdapter(
                recorder,
                (request, requestContext) -> {
                    throw new AssertionError("HTTP transport should not be used");
                },
                ignoredContext -> delegate);
        CopilotWebSocketHandler observed = adapter.open(context);
        CopilotWebSocketMessage requestMessage = CopilotWebSocketMessage.fromText("private request");
        CopilotWebSocketMessage responseMessage = CopilotWebSocketMessage.fromText("private response");

        observed.sendRequestMessage(requestMessage);
        observed.sendResponseMessage(responseMessage);
        observed.close(CopilotWebSocketCloseStatus.NORMAL_CLOSURE);

        assertSame(requestMessage, forwarded.get(0));
        assertSame(responseMessage, forwarded.get(1));
        List<JsonNode> records = records();
        assertEquals(List.of("REQUEST", "REQUEST", "RESPONSE", "TERMINAL"),
                records.stream().map(node -> node.get("eventType").asText()).toList());
        assertTrue(records.stream().allMatch(node ->
                node.get("runId").asText().equals(records.getFirst().get("runId").asText())));
        assertEquals("SUCCEEDED", records.getLast().get("status").asText());
        String output = Files.readString(diagnosticFile(), StandardCharsets.UTF_8);
        assertFalse(output.contains("private request"));
        assertFalse(output.contains("private response"));
    }

    @Test
    void optInHttpDiagnosticsCaptureHeadersAndBodiesWithoutChangingTransport() throws Exception {
        TestAdapter adapter = new TestAdapter(rawRecorder(), (request, context) -> {
            var received = new CompletableFuture<byte[]>();
            var chunks = new java.io.ByteArrayOutputStream();
            request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
                public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
                public void onNext(ByteBuffer buffer) {
                    byte[] bytes = new byte[buffer.remaining()];
                    buffer.get(bytes);
                    chunks.writeBytes(bytes);
                }
                public void onError(Throwable error) { received.completeExceptionally(error); }
                public void onComplete() { received.complete(chunks.toByteArray()); }
            });
            assertEquals("request body", new String(received.join(), StandardCharsets.UTF_8));
            var response = httpResponse(request, new ByteArrayInputStream("response body".getBytes(StandardCharsets.UTF_8)));
            when(response.headers()).thenReturn(HttpHeaders.of(
                    Map.of("Set-Cookie", List.of("session=test-response-cookie")), (name, value) -> true));
            return response;
        }, null);
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://example.test/inference?model=test"))
                .header("Authorization", "Bearer test-secret")
                .header("Cookie", "session=test-request-cookie")
                .POST(HttpRequest.BodyPublishers.ofString("request body"))
                .build();

        assertEquals("response body", new String(adapter.send(request, context(false)).body().readAllBytes(),
                StandardCharsets.UTF_8));
        String output = Files.readString(diagnosticFile());
        assertFalse(output.contains("test-secret"));
        assertFalse(output.contains("test-request-cookie"));
        assertFalse(output.contains("test-response-cookie"));
        assertTrue(output.contains("[redacted]"));
        assertTrue(output.contains("https://example.test/inference?model=test"));
        assertFalse(output.contains("payloadBase64"));
        assertTrue(output.contains("\"payloadText\":\"request body\""));
        assertTrue(output.contains("\"payloadText\":\"response body\""));
        if (Files.getFileStore(diagnosticFile()).supportsFileAttributeView("posix")) {
            assertEquals(java.util.Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                    Files.getPosixFilePermissions(diagnosticFile()));
        }
    }

    @Test
    void optInWebSocketDiagnosticsCaptureBothDirectionsAndMarkUnavailableHandshakeHeaders() throws Exception {
        var delegate = new CopilotWebSocketHandler(context(false)) {
            @Override public void sendRequestMessage(CopilotWebSocketMessage message) {}
            @Override public void sendResponseMessage(CopilotWebSocketMessage message) {}
            @Override public void close(CopilotWebSocketCloseStatus status) {}
        };
        var ctx = context(false).withUrl("wss://example.test/model")
                .withHeaders(Map.of("Cookie", List.of("session=test-ws-cookie")));
        var adapter = new TestAdapter(rawRecorder(), null, ignored -> delegate);
        var handler = adapter.open(ctx);
        handler.sendRequestMessage(CopilotWebSocketMessage.fromText("ws request"));
        handler.sendResponseMessage(CopilotWebSocketMessage.fromText("中文响应"));
        handler.sendResponseMessage(new CopilotWebSocketMessage(new byte[]{(byte) 0xff}, true));
        handler.close(CopilotWebSocketCloseStatus.NORMAL_CLOSURE);

        String output = Files.readString(diagnosticFile());
        assertTrue(output.contains("wss://example.test/model"));
        assertFalse(output.contains("test-ws-cookie"));
        assertTrue(output.contains("[redacted]"));
        assertTrue(records().stream().allMatch(record ->
                "copilot-session-test".equals(record.path("copilotSessionId").asText())));
        assertFalse(output.contains("payloadBase64"));
        assertTrue(output.contains("\"payloadText\":\"ws request\""));
        assertTrue(output.contains("\"payloadText\":\"中文响应\""));
        assertTrue(records().stream().anyMatch(record -> {
            JsonNode detail = record.path("detail");
            return detail.path("binary").asBoolean()
                    && detail.path("byteLength").asInt(-1) == 1
                    && !detail.has("payloadText");
        }));
        assertTrue(output.contains("handshake_response_headers_unavailable"));
    }

    @Test
    void readableHttpBodyPreservesUtf8AcrossTransportChunks() throws Exception {
        byte[] text = "中文".getBytes(StandardCharsets.UTF_8);
        HttpRequest.BodyPublisher body = new HttpRequest.BodyPublisher() {
            public long contentLength() { return text.length; }
            public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
                subscriber.onSubscribe(new Flow.Subscription() {
                    public void request(long n) {
                        for (byte b : text) subscriber.onNext(ByteBuffer.wrap(new byte[]{b}));
                        subscriber.onComplete();
                    }
                    public void cancel() {}
                });
            }
        };
        var adapter = new TestAdapter(rawRecorder(), (request, ctx) -> {
            request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
                public void onSubscribe(Flow.Subscription subscription) { subscription.request(1); }
                public void onNext(ByteBuffer buffer) {}
                public void onError(Throwable error) { throw new AssertionError(error); }
                public void onComplete() {}
            });
            return httpResponse(request, new ByteArrayInputStream(text));
        }, null);
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://example.test/"))
                .POST(body).build();
        try (InputStream response = adapter.send(request, context(false)).body()) {
            while (response.read() != -1) {}
        }
        for (String event : List.of("REQUEST_BODY", "RESPONSE_BODY")) {
            String result = records().stream().filter(n -> event.equals(n.get("eventType").asText()))
                    .map(n -> n.path("detail").path("payloadText").asText(""))
                    .collect(java.util.stream.Collectors.joining());
            assertEquals("中文", result);
        }
    }

    @Test
    void rawDiagnosticsPreserveRealHttpStreaming() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/test", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Set-Cookie", "session=local-test");
            exchange.sendResponseHeaders(200, body.length);
            try (var response = exchange.getResponseBody()) {
                response.write(body);
            }
        });
        server.start();
        try {
            var adapter = new TestAdapter(rawRecorder(), null, null);
            HttpRequest request = HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/test"))
                    .POST(HttpRequest.BodyPublishers.ofString("local request")).build();
            var response = adapter.send(request, context(false));
            assertEquals(200, response.statusCode());
            assertEquals("local request", new String(response.body().readAllBytes(), StandardCharsets.UTF_8));
            String output = Files.readString(diagnosticFile());
            assertFalse(output.contains("session=local-test"));
            assertFalse(output.contains("payloadBase64"));
            assertTrue(output.contains("\"payloadText\":\"local request\""));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void exchangeLogRecordsHttpRequestAndFinalResponseWithoutStreamEvents() throws Exception {
        String sse = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"part\"}\n\n"
                + "data: {\"type\":\"response.completed\",\"response\":{\"output\":[{\"text\":\"complete\"}]}}\n\n";
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/test", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (var body = exchange.getResponseBody()) {
                body.write(sse.getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        try {
            var adapter = new TestAdapter(exchangeRecorder(), null, null);
            HttpRequest request = HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/test"))
                    .header("Cookie", "session=example")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"prompt\":\"hello\"}")).build();
            try (var response = adapter.send(request, context(false)).body()) {
                assertEquals(sse, new String(response.readAllBytes(), StandardCharsets.UTF_8));
            }
            String log = Files.readString(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl"));
            assertFalse(log.contains("session=example"));
            assertTrue(log.contains("[redacted]"));
            assertTrue(log.contains("hello"));
            assertTrue(log.contains("complete"));
            assertFalse(log.contains("response.output_text.delta"));
            var records = Files.readAllLines(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl"));
            assertEquals("hello", JSON.readTree(records.getFirst()).path("body").path("prompt").asText());
            assertEquals("complete", JSON.readTree(records.getLast()).path("body")
                    .path("response").path("output").get(0).path("text").asText());
            assertEquals(java.util.Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                    Files.getPosixFilePermissions(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void exchangeLogRecordsCopilotSessionIdAlongsideRunId() throws Exception {
        var adapter = new TestAdapter(exchangeRecorder(), (request, ignoredContext) ->
                httpResponse(request, new ByteArrayInputStream("response".getBytes(StandardCharsets.UTF_8))), null);
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://example.test/inference")).GET().build();

        try (var response = adapter.send(request, context(false)).body()) {
            response.readAllBytes();
        }

        var records = Files.readAllLines(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl"))
                .stream()
                .map(line -> {
                    try {
                        return JSON.readTree(line);
                    } catch (IOException error) {
                        throw new IllegalStateException(error);
                    }
                })
                .toList();
        assertEquals(2, records.size());
        assertEquals("copilot-session-test", records.getFirst().path("copilotSessionId").asText());
        assertEquals(records.getFirst().path("runId").asText(), records.getLast().path("runId").asText());
        assertFalse(records.getFirst().path("runId").asText().isBlank());
        assertEquals("copilot-session-test", records.getLast().path("copilotSessionId").asText());

        Path runLog = tempDir.resolve("copilot-diagnostics")
                .resolve(records.getFirst().path("runId").asText() + ".jsonl");
        var runEntries = Files.readAllLines(runLog).stream()
                .map(line -> {
                    try {
                        return JSON.readTree(line);
                    } catch (IOException error) {
                        throw new IllegalStateException(error);
                    }
                })
                .toList();
        assertTrue(runEntries.stream().allMatch(record ->
                "copilot-session-test".equals(record.path("copilotSessionId").asText())));
    }

    @Test
    void exchangeLogRecordsWebSocketFinalResponsesButNotDeltas() throws Exception {
        var delegate = new CopilotWebSocketHandler(context(false)) {
            @Override public void sendRequestMessage(CopilotWebSocketMessage message) {}
            @Override public void sendResponseMessage(CopilotWebSocketMessage message) {}
            @Override public void close(CopilotWebSocketCloseStatus status) {}
        };
        var adapter = new TestAdapter(exchangeRecorder(), null, ignored -> delegate);
        var handler = adapter.open(context(false).withUrl("wss://example.test/model"));
        handler.sendRequestMessage(CopilotWebSocketMessage.fromText("{\"type\":\"response.create\",\"input\":\"hello\"}"));
        handler.sendResponseMessage(CopilotWebSocketMessage.fromText("{\"type\":\"response.output_text.delta\",\"delta\":\"part\"}"));
        handler.sendResponseMessage(CopilotWebSocketMessage.fromText("{\"type\":\"response.completed\",\"response\":{\"output\":\"complete\"}}"));
        handler.close(CopilotWebSocketCloseStatus.NORMAL_CLOSURE);

        String log = Files.readString(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl"));
        assertTrue(log.contains("hello"));
        assertTrue(log.contains("response.completed"));
        assertTrue(log.contains("complete"));
        assertFalse(log.contains("response.output_text.delta"));
        var records = Files.readAllLines(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl"));
        assertEquals("hello", JSON.readTree(records.getFirst()).path("body").path("input").asText());
        assertEquals("complete", JSON.readTree(records.getLast()).path("body")
                .path("response").path("output").asText());
    }

    @Test
    void exchangeLogDoesNotRecordWebSocketInputFragments() throws Exception {
        var delegate = new CopilotWebSocketHandler(context(false)) {
            @Override public void sendRequestMessage(CopilotWebSocketMessage message) {}
            @Override public void sendResponseMessage(CopilotWebSocketMessage message) {}
            @Override public void close(CopilotWebSocketCloseStatus status) {}
        };
        var handler = new TestAdapter(exchangeRecorder(), null, ignored -> delegate)
                .open(context(false).withUrl("wss://example.test/model"));
        handler.sendRequestMessage(CopilotWebSocketMessage.fromText("{\"type\":\"input_audio_buffer.append\",\"audio\":\"fragment\"}"));
        handler.sendRequestMessage(CopilotWebSocketMessage.fromText("{\"type\":\"response.create\",\"input\":\"complete\"}"));
        handler.sendResponseMessage(CopilotWebSocketMessage.fromText("{\"type\":\"response.completed\",\"response\":{}}"));
        handler.close(CopilotWebSocketCloseStatus.NORMAL_CLOSURE);

        String log = Files.readString(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl"));
        assertFalse(log.contains("fragment"));
        assertTrue(log.contains("complete"));
        assertEquals(2, Files.readAllLines(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl")).size());
    }

    @Test
    void exchangeLogHandlesSseAndUtf8SplitAcrossReads() throws Exception {
        String sse = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"中\"}\r\n\r\n"
                + "data: {\"type\":\"response.completed\",\"response\":{\"text\":\"中文\"}}\r\n\r\n";
        var adapter = new TestAdapter(exchangeRecorder(), (request, ctx) -> {
            var response = httpResponse(request, new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)));
            when(response.headers()).thenReturn(HttpHeaders.of(
                    Map.of("Content-Type", List.of("text/event-stream")), (name, value) -> true));
            return response;
        }, null);
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://example.test/")).GET().build();

        try (InputStream response = adapter.send(request, context(false)).body()) {
            while (response.read() != -1) { }
        }

        var lines = Files.readAllLines(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl"));
        JsonNode response = JSON.readTree(lines.getLast());
        assertTrue(response.path("complete").asBoolean());
        assertEquals("中文", response.path("body").path("response").path("text").asText());
        assertEquals("response.completed", response.path("body").path("type").asText());
    }

    @Test
    void exchangeLogMarksEarlyClosedHttpResponseIncomplete() throws Exception {
        var adapter = new TestAdapter(exchangeRecorder(), (request, ctx) ->
                httpResponse(request, new ByteArrayInputStream("complete body".getBytes(StandardCharsets.UTF_8))), null);
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://example.test/")).GET().build();

        try (InputStream response = adapter.send(request, context(false)).body()) {
            assertEquals('c', response.read());
        }

        var records = Files.readAllLines(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl"));
        JsonNode response = JSON.readTree(records.getLast());
        assertEquals("RESPONSE", response.path("eventType").asText());
        assertFalse(response.path("complete").asBoolean());
    }

    @Test
    void exchangeLogMarksUnsentRequestBodyIncomplete() throws Exception {
        var adapter = new TestAdapter(exchangeRecorder(), (request, ctx) ->
                httpResponse(request, new ByteArrayInputStream(new byte[0])), null);
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://example.test/"))
                .POST(HttpRequest.BodyPublishers.ofString("not sent")).build();

        try (InputStream response = adapter.send(request, context(false)).body()) {
            response.readAllBytes();
        }

        var lines = Files.readAllLines(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl"));
        JsonNode recorded = JSON.readTree(lines.getFirst());
        assertEquals("REQUEST", recorded.path("eventType").asText());
        assertFalse(recorded.path("complete").asBoolean());
    }

    @Test
    void exchangeLogPreservesCompleteHttpErrorResponse() throws Exception {
        var adapter = new TestAdapter(exchangeRecorder(), (request, ctx) -> {
            var response = httpResponse(request, new ByteArrayInputStream("{\"error\":\"quota\"}".getBytes(StandardCharsets.UTF_8)));
            when(response.statusCode()).thenReturn(429);
            return response;
        }, null);
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://example.test/")).GET().build();

        try (InputStream response = adapter.send(request, context(false)).body()) {
            response.readAllBytes();
        }

        var lines = Files.readAllLines(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl"));
        JsonNode response = JSON.readTree(lines.getLast());
        assertTrue(response.path("complete").asBoolean());
        assertEquals("FAILED", response.path("status").asText());
        assertEquals("quota", response.path("body").path("error").asText());
    }

    @Test
    void exchangeLogMarksMissingWebSocketTerminalEventIncomplete() throws Exception {
        var delegate = new CopilotWebSocketHandler(context(false)) {
            @Override public void sendRequestMessage(CopilotWebSocketMessage message) {}
            @Override public void sendResponseMessage(CopilotWebSocketMessage message) {}
            @Override public void close(CopilotWebSocketCloseStatus status) {}
        };
        var handler = new TestAdapter(exchangeRecorder(), null, ignored -> delegate)
                .open(context(false).withUrl("wss://example.test/model"));
        handler.sendRequestMessage(CopilotWebSocketMessage.fromText("{\"type\":\"response.create\"}"));
        handler.sendResponseMessage(CopilotWebSocketMessage.fromText("{\"type\":\"response.output_text.delta\",\"delta\":\"part\"}"));
        handler.close(CopilotWebSocketCloseStatus.NORMAL_CLOSURE);

        var lines = Files.readAllLines(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl"));
        JsonNode response = JSON.readTree(lines.getLast());
        assertEquals("RESPONSE", response.path("eventType").asText());
        assertFalse(response.path("complete").asBoolean());
        assertFalse(response.path("body").asText().contains("part"));
    }

    @Test
    void exchangeLogDoesNotMisattributeOverlappingWebSocketResponses() throws Exception {
        var delegate = new CopilotWebSocketHandler(context(false)) {
            @Override public void sendRequestMessage(CopilotWebSocketMessage message) {}
            @Override public void sendResponseMessage(CopilotWebSocketMessage message) {}
            @Override public void close(CopilotWebSocketCloseStatus status) {}
        };
        var handler = new TestAdapter(exchangeRecorder(), null, ignored -> delegate)
                .open(context(false).withUrl("wss://example.test/model"));
        handler.sendRequestMessage(CopilotWebSocketMessage.fromText("{\"type\":\"response.create\",\"input\":\"first\"}"));
        handler.sendRequestMessage(CopilotWebSocketMessage.fromText("{\"type\":\"response.create\",\"input\":\"second\"}"));
        handler.sendResponseMessage(CopilotWebSocketMessage.fromText("{\"type\":\"response.created\",\"response\":{\"id\":\"a\"}}"));
        handler.sendResponseMessage(CopilotWebSocketMessage.fromText("{\"type\":\"response.created\",\"response\":{\"id\":\"b\"}}"));
        handler.sendResponseMessage(CopilotWebSocketMessage.fromText("{\"type\":\"response.completed\",\"response\":{\"id\":\"b\",\"output\":\"second-result\"}}"));
        handler.sendResponseMessage(CopilotWebSocketMessage.fromText("{\"type\":\"response.completed\",\"response\":{\"id\":\"a\",\"output\":\"first-result\"}}"));
        handler.close(CopilotWebSocketCloseStatus.NORMAL_CLOSURE);

        var lines = Files.readAllLines(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl"));
        var entries = new ArrayList<JsonNode>();
        for (String line : lines) entries.add(JSON.readTree(line));
        assertEquals(4, entries.size());
        assertEquals(2, entries.stream().filter(e -> e.path("eventType").asText().equals("REQUEST")).count());
        var responses = entries.stream().filter(e -> e.path("eventType").asText().equals("RESPONSE")).toList();
        assertEquals(2, responses.size());
        assertTrue(responses.stream().allMatch(e -> e.path("exchangeId").isNull()));
        assertTrue(responses.stream().anyMatch(e -> e.path("body").path("response").path("output").asText().equals("first-result")));
        assertTrue(responses.stream().anyMatch(e -> e.path("body").path("response").path("output").asText().equals("second-result")));
    }

    @Test
    void observesResponsesOnTheSdkForwarderItself() throws Exception {
        CopilotDiagnosticRecorder recorder = recorder();
        CopilotRequestContext context = context(false);
        TestAdapter adapter = new TestAdapter(
                recorder,
                (request, requestContext) -> {
                    throw new AssertionError("HTTP transport should not be used");
                },
                null);

        assertTrue(adapter.open(context) instanceof CopilotWebSocketForwarder);
    }

    @Test
    void recordsSanitizedHttpErrorsWithoutChangingTheThrownFailure() throws IOException {
        CopilotDiagnosticRecorder recorder = recorder();
        CopilotRequestContext context = context(false);
        IOException failure = new IOException("Authorization: Bearer TOP_SECRET prompt=PRIVATE");
        TestAdapter adapter = new TestAdapter(
                recorder,
                (request, requestContext) -> {
                    throw failure;
                },
                ignoredContext -> mock(CopilotWebSocketHandler.class));
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://example.test/inference"))
                .GET()
                .build();

        assertSame(failure, assertThrows(IOException.class, () -> adapter.send(request, context)));

        String output = Files.readString(diagnosticFile(), StandardCharsets.UTF_8);
        assertTrue(output.contains("\"errorCategory\":\"TRANSPORT\""));
        assertFalse(output.contains("TOP_SECRET"));
        assertFalse(output.contains("PRIVATE"));
    }

    @Test
    void cancellationIsRecordedAsTheWebSocketTerminalState() throws Exception {
        CopilotDiagnosticRecorder recorder = recorder();
        CompletableFuture<Void> cancellation = new CompletableFuture<>();
        CopilotRequestContext context =
                CopilotWebSocketTestContext.create("sdk-request", cancellation);
        CopilotWebSocketHandler delegate = new CopilotWebSocketHandler(context) {
            @Override
            public void sendRequestMessage(CopilotWebSocketMessage message) {}
        };
        TestAdapter adapter = new TestAdapter(
                recorder,
                (request, requestContext) -> {
                    throw new AssertionError("HTTP transport should not be used");
                },
                ignoredContext -> delegate);

        adapter.open(context);
        cancellation.complete(null);

        assertEquals("CANCELLED", records().getLast().get("status").asText());
    }

    private CopilotDiagnosticRecorder recorder() {
        CopilotProperties properties = new CopilotProperties();
        properties.getDiagnostics().setEnabled(true);
        return new CopilotDiagnosticRecorder(properties, tempDir, Clock.systemUTC());
    }

    private CopilotDiagnosticRecorder rawRecorder() {
        var source = new MapConfigurationPropertySource(Map.of(
                "mateclaw.copilot.diagnostics.enabled", "true",
                "mateclaw.copilot.diagnostics.raw-enabled", "true"));
        var properties = new Binder(source).bind("mateclaw.copilot", Bindable.of(CopilotProperties.class)).get();
        return new CopilotDiagnosticRecorder(properties, tempDir, Clock.systemUTC());
    }

    private CopilotDiagnosticRecorder exchangeRecorder() {
        var source = new MapConfigurationPropertySource(Map.of(
                "mateclaw.copilot.diagnostics.enabled", "true",
                "mateclaw.copilot.diagnostics.exchange-enabled", "true"));
        var properties = new Binder(source).bind("mateclaw.copilot", Bindable.of(CopilotProperties.class)).get();
        return new CopilotDiagnosticRecorder(properties, tempDir, Clock.systemUTC());
    }

    private CopilotRequestContext context(boolean cancelled) {
        CompletableFuture<Void> cancellation = new CompletableFuture<>();
        if (cancelled) {
            cancellation.complete(null);
        }
        return CopilotWebSocketTestContext.create("sdk-request", "copilot-session-test", cancellation);
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<InputStream> httpResponse(
            HttpRequest request, InputStream body) throws IOException {
        HttpResponse<InputStream> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.request()).thenReturn(request);
        when(response.body()).thenReturn(body);
        when(response.headers()).thenReturn(HttpHeaders.of(
                Map.of("Content-Length", List.of(Integer.toString(body.available()))),
                (name, value) -> true));
        when(response.previousResponse()).thenReturn(java.util.Optional.empty());
        when(response.sslSession()).thenReturn(java.util.Optional.empty());
        when(response.uri()).thenReturn(request.uri());
        when(response.version()).thenReturn(HttpClient.Version.HTTP_1_1);
        return response;
    }

    private List<JsonNode> records() throws IOException {
        String output = Files.readString(diagnosticFile(), StandardCharsets.UTF_8);
        return output.lines().map(line -> {
            try {
                return JSON.readTree(line);
            } catch (IOException error) {
                throw new IllegalStateException(error);
            }
        }).toList();
    }

    private Path diagnosticFile() throws IOException {
        try (var files = Files.list(tempDir.resolve("copilot-diagnostics"))) {
            return files.filter(path -> path.getFileName().toString().endsWith(".jsonl"))
                    .findFirst()
                    .orElseThrow();
        }
    }

    private static final class CountingInputStream extends ByteArrayInputStream {
        private int readCount;

        CountingInputStream(byte[] bytes) {
            super(bytes);
        }

        @Override
        public synchronized int read() {
            int value = super.read();
            if (value >= 0) {
                readCount++;
            }
            return value;
        }

        @Override
        public synchronized int read(byte[] bytes, int offset, int length) {
            int count = super.read(bytes, offset, length);
            if (count > 0) {
                readCount += count;
            }
            return count;
        }

        int readCount() {
            return readCount;
        }
    }

    private static final class TestAdapter extends CopilotRequestHandlerAdapter {
        TestAdapter(
                CopilotDiagnosticRecorder recorder,
                HttpTransport httpTransport,
                WebSocketFactory webSocketFactory) {
            super(recorder, httpTransport, webSocketFactory);
        }

        HttpResponse<InputStream> send(
                HttpRequest request, CopilotRequestContext context) throws Exception {
            return sendRequest(request, context);
        }

        CopilotWebSocketHandler open(CopilotRequestContext context) throws Exception {
            return openWebSocket(context);
        }
    }
}
