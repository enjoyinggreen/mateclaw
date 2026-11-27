package vip.mate.llm.copilot;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.SystemEnvironmentPropertySource;

class CopilotDiagnosticRecorderTest {
    private static final Instant NOW = Instant.parse("2026-11-20T12:00:00Z");

    @TempDir
    Path tempDir;

    @Test
    void diagnosticsAreOffByDefault() throws IOException {
        AtomicInteger writes = new AtomicInteger();
        CopilotDiagnosticRecorder recorder = new CopilotDiagnosticRecorder(
                new CopilotProperties(),
                tempDir,
                Clock.fixed(NOW, ZoneOffset.UTC),
                (path, bytes) -> writes.incrementAndGet());

        CopilotDiagnosticRecorder.Run run = recorder.beginRun(CopilotDiagnosticRecorder.Transport.HTTP);

        assertFalse(run.record(
                CopilotDiagnosticRecorder.EventType.REQUEST,
                CopilotDiagnosticRecorder.Status.STARTED,
                10,
                0,
                1,
                null));
        assertTrue(run.id().matches("[0-9a-f-]{36}"));
        assertFalse(Files.exists(tempDir.resolve("copilot-diagnostics")));
        assertTrue(writes.get() == 0);
    }

    @Test
    void rawFlagAloneDoesNotEnableDiagnostics() {
        CopilotProperties properties = new CopilotProperties();
        properties.getDiagnostics().setRawEnabled(true);
        CopilotDiagnosticRecorder recorder =
                new CopilotDiagnosticRecorder(properties, tempDir, Clock.fixed(NOW, ZoneOffset.UTC));
        var run = recorder.beginRun(CopilotDiagnosticRecorder.Transport.HTTP);

        run.recordDetail(CopilotDiagnosticRecorder.EventType.REQUEST_HEADERS, Map.of("secret", "test"));
        assertFalse(Files.exists(tempDir.resolve("copilot-diagnostics")));
    }

    @Test
    void writesOnlySanitizedMetadataAndNeverExceptionMessages() throws IOException {
        CopilotProperties properties = enabledProperties();
        CopilotDiagnosticRecorder recorder =
                new CopilotDiagnosticRecorder(properties, tempDir, Clock.fixed(NOW, ZoneOffset.UTC));
        CopilotDiagnosticRecorder.Run run = recorder.beginRun(CopilotDiagnosticRecorder.Transport.WEBSOCKET);

        assertTrue(run.record(
                CopilotDiagnosticRecorder.EventType.ERROR,
                CopilotDiagnosticRecorder.Status.FAILED,
                12,
                0,
                30,
                new IllegalStateException(
                        "Authorization: Bearer TOP_SECRET prompt=PRIVATE toolArgs=PRIVATE_ARGS")));

        String output = Files.readString(run.file(), StandardCharsets.UTF_8);
        assertTrue(output.contains(run.id()));
        assertTrue(output.contains("\"transport\":\"WEBSOCKET\""));
        assertTrue(output.contains("\"eventType\":\"ERROR\""));
        assertTrue(output.contains("\"errorCategory\":\"SDK\""));
        assertFalse(output.contains("TOP_SECRET"));
        assertFalse(output.contains("PRIVATE"));
        assertFalse(output.contains("Authorization"));
    }

    @Test
    void enforcesPerRunByteCapAndPreservesTerminalMetadataWithinIt() throws IOException {
        CopilotProperties properties = enabledProperties();
        properties.getDiagnostics().setMaxBytesPerRun(1_200);
        CopilotDiagnosticRecorder recorder =
                new CopilotDiagnosticRecorder(properties, tempDir, Clock.fixed(NOW, ZoneOffset.UTC));
        CopilotDiagnosticRecorder.Run run = recorder.beginRun(CopilotDiagnosticRecorder.Transport.HTTP);

        for (int i = 0; i < 100; i++) {
            run.record(
                    CopilotDiagnosticRecorder.EventType.REQUEST,
                    CopilotDiagnosticRecorder.Status.STARTED,
                    123,
                    0,
                    i,
                    null);
        }
        assertTrue(run.record(
                CopilotDiagnosticRecorder.EventType.TERMINAL,
                CopilotDiagnosticRecorder.Status.SUCCEEDED,
                123,
                456,
                789,
                null));

        byte[] output = Files.readAllBytes(run.file());
        assertTrue(output.length <= 1_200);
        assertTrue(new String(output, StandardCharsets.UTF_8).contains("\"eventType\":\"TERMINAL\""));
    }

    @Test
    void removesExpiredFilesUsingInjectedClock() throws IOException {
        CopilotProperties properties = enabledProperties();
        Path directory = tempDir.resolve("copilot-diagnostics");
        Files.createDirectories(directory);
        Path expired = Files.writeString(directory.resolve("expired.jsonl"), "{}\n");
        Path retained = Files.writeString(directory.resolve("retained.jsonl"), "{}\n");
        Files.setLastModifiedTime(
                expired, FileTime.from(NOW.minus(Duration.ofDays(8))));
        Files.setLastModifiedTime(
                retained, FileTime.from(NOW.minus(Duration.ofDays(6))));
        CopilotDiagnosticRecorder recorder =
                new CopilotDiagnosticRecorder(properties, tempDir, Clock.fixed(NOW, ZoneOffset.UTC));

        recorder.beginRun(CopilotDiagnosticRecorder.Transport.HTTP);

        assertFalse(Files.exists(expired));
        assertTrue(Files.exists(retained));
    }

    @Test
    void writeFailuresDoNotEscapeIntoInference() {
        CopilotProperties properties = enabledProperties();
        CopilotDiagnosticRecorder recorder = new CopilotDiagnosticRecorder(
                properties,
                tempDir,
                Clock.fixed(NOW, ZoneOffset.UTC),
                (path, bytes) -> {
                    throw new IOException("token=SECRET prompt=PRIVATE");
                });
        CopilotDiagnosticRecorder.Run run = recorder.beginRun(CopilotDiagnosticRecorder.Transport.HTTP);

        assertDoesNotThrow(() -> run.record(
                CopilotDiagnosticRecorder.EventType.TERMINAL,
                CopilotDiagnosticRecorder.Status.SUCCEEDED,
                1,
                1,
                1,
                null));
    }

    @Test
    void rawDiagnosticsMarkTruncationAndKeepTerminalWithinCap() throws IOException {
        CopilotProperties properties = enabledProperties();
        properties.getDiagnostics().setRawEnabled(true);
        properties.getDiagnostics().setMaxBytesPerRun(1_200);
        CopilotDiagnosticRecorder recorder =
                new CopilotDiagnosticRecorder(properties, tempDir, Clock.fixed(NOW, ZoneOffset.UTC));
        CopilotDiagnosticRecorder.Run run = recorder.beginRun(CopilotDiagnosticRecorder.Transport.HTTP);

        run.recordDetail(CopilotDiagnosticRecorder.EventType.REQUEST_BODY, Map.of("payloadText", "x".repeat(4_000)));
        assertTrue(run.record(CopilotDiagnosticRecorder.EventType.TERMINAL,
                CopilotDiagnosticRecorder.Status.SUCCEEDED, 3_000, 0, 1, null));

        String output = Files.readString(run.file());
        assertTrue(Files.size(run.file()) <= 1_200);
        assertTrue(output.contains("\"rawDataTruncated\":true"));
        assertTrue(output.contains("\"eventType\":\"TERMINAL\""));
        assertFalse(output.contains("x".repeat(4_000)));
    }

    @Test
    void rawRunsShareOneFileAndKeepIndependentLimits() throws IOException {
        CopilotProperties properties = enabledProperties();
        properties.getDiagnostics().setRawEnabled(true);
        properties.getDiagnostics().setMaxBytesPerRun(1_200);
        var recorder = new CopilotDiagnosticRecorder(properties, tempDir, Clock.fixed(NOW, ZoneOffset.UTC));
        var first = recorder.beginRun(CopilotDiagnosticRecorder.Transport.HTTP);
        var second = recorder.beginRun(CopilotDiagnosticRecorder.Transport.WEBSOCKET);

        first.recordDetail(CopilotDiagnosticRecorder.EventType.REQUEST_BODY, Map.of("payloadText", "first"));
        second.recordDetail(CopilotDiagnosticRecorder.EventType.RESPONSE_BODY, Map.of("payloadText", "second"));
        first.recordDetail(CopilotDiagnosticRecorder.EventType.REQUEST_BODY, Map.of("payloadText", "x".repeat(4_000)));
        assertTrue(first.record(CopilotDiagnosticRecorder.EventType.TERMINAL,
                CopilotDiagnosticRecorder.Status.SUCCEEDED, 0, 0, 0, null));
        assertTrue(second.record(CopilotDiagnosticRecorder.EventType.TERMINAL,
                CopilotDiagnosticRecorder.Status.SUCCEEDED, 0, 0, 0, null));

        Path log = tempDir.resolve("copilot-diagnostics/copilot-raw.jsonl");
        assertEquals(log, first.file());
        assertEquals(log, second.file());
        String text = Files.readString(log);
        assertTrue(text.contains(first.id()));
        assertTrue(text.contains(second.id()));
        assertTrue(text.contains("\"payloadText\":\"first\""));
        assertTrue(text.contains("\"payloadText\":\"second\""));
        assertTrue(text.contains("\"rawDataTruncated\":true"));
    }

    @Test
    void simultaneousRawRunsPreserveCompleteJsonLines() throws Exception {
        CopilotProperties properties = enabledProperties();
        properties.getDiagnostics().setRawEnabled(true);
        var recorder = new CopilotDiagnosticRecorder(properties, tempDir, Clock.fixed(NOW, ZoneOffset.UTC));
        int count = 24;
        var ready = new CountDownLatch(count);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(count)) {
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < count; i++) {
                tasks.add(executor.submit(() -> {
                    var run = recorder.beginRun(CopilotDiagnosticRecorder.Transport.HTTP);
                    ready.countDown();
                    start.await();
                    run.recordDetail(CopilotDiagnosticRecorder.EventType.REQUEST_BODY, Map.of("payloadText", "test"));
                    assertTrue(run.record(CopilotDiagnosticRecorder.EventType.TERMINAL,
                            CopilotDiagnosticRecorder.Status.SUCCEEDED, 0, 0, 0, null));
                    return null;
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (var task : tasks) task.get(10, TimeUnit.SECONDS);
        }
        var json = new ObjectMapper();
        var lines = Files.readAllLines(tempDir.resolve("copilot-diagnostics/copilot-raw.jsonl"));
        assertEquals(count * 2, lines.size());
        var ids = new java.util.HashSet<String>();
        for (String line : lines) ids.add(json.readTree(line).get("runId").asText());
        assertEquals(count, ids.size());
    }

    @Test
    void sharedRawLogPrunesExpiredEntriesButRetainsRecentEntries() throws IOException {
        CopilotProperties properties = enabledProperties();
        properties.getDiagnostics().setRawEnabled(true);
        Path directory = tempDir.resolve("copilot-diagnostics");
        Files.createDirectories(directory);
        Path file = directory.resolve("copilot-raw.jsonl");
        Files.createFile(file, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
        Files.writeString(file, "{\"timestamp\":\"2026-11-12T12:00:00Z\",\"runId\":\"expired\"}\n"
                + "{\"timestamp\":\"2026-11-19T12:00:00Z\",\"runId\":\"recent\"}\n");

        var recorder = new CopilotDiagnosticRecorder(properties, tempDir, Clock.fixed(NOW, ZoneOffset.UTC));
        recorder.beginRun(CopilotDiagnosticRecorder.Transport.HTTP);

        String text = Files.readString(file);
        assertFalse(text.contains("expired"));
        assertTrue(text.contains("recent"));
    }

    @Test
    void expiredRawEntriesArePrunedEvenAfterRawModeIsDisabled() throws IOException {
        Path directory = tempDir.resolve("copilot-diagnostics");
        Files.createDirectories(directory);
        Path file = directory.resolve("copilot-raw.jsonl");
        Files.createFile(file, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
        Files.writeString(file, "{\"timestamp\":\"2026-11-12T12:00:00Z\",\"runId\":\"expired\"}\n");

        var recorder = new CopilotDiagnosticRecorder(enabledProperties(), tempDir, Clock.fixed(NOW, ZoneOffset.UTC));
        recorder.beginRun(CopilotDiagnosticRecorder.Transport.HTTP);

        assertFalse(Files.readString(file).contains("expired"));
    }

    @Test
    void expiredExchangeEntriesArePrunedWithoutDeletingRecentEntries() throws IOException {
        Path directory = tempDir.resolve("copilot-diagnostics");
        Files.createDirectories(directory);
        Path file = directory.resolve("copilot-exchanges.jsonl");
        Files.createFile(file, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
        Files.writeString(file, "{\"timestamp\":\"2026-11-12T12:00:00Z\",\"runId\":\"expired\"}\n"
                + "{\"timestamp\":\"2026-11-19T12:00:00Z\",\"runId\":\"recent\"}\n");

        var recorder = new CopilotDiagnosticRecorder(enabledProperties(), tempDir, Clock.fixed(NOW, ZoneOffset.UTC));
        recorder.beginRun(CopilotDiagnosticRecorder.Transport.HTTP);

        assertFalse(Files.readString(file).contains("expired"));
        assertTrue(Files.readString(file).contains("recent"));
    }

    @Test
    void retentionPrunesExchangeEntriesLargerThanJsonParserStringLimit() throws IOException {
        Path directory = tempDir.resolve("copilot-diagnostics");
        Files.createDirectories(directory);
        Path file = directory.resolve("copilot-exchanges.jsonl");
        Files.createFile(file, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
        Files.writeString(file, "{\"timestamp\":\"2026-11-12T12:00:00Z\",\"body\":\""
                + "x".repeat(21 * 1024 * 1024) + "\"}\n"
                + "{\"timestamp\":\"2026-11-19T12:00:00Z\",\"runId\":\"recent\"}\n");

        var recorder = new CopilotDiagnosticRecorder(enabledProperties(), tempDir, Clock.fixed(NOW, ZoneOffset.UTC));
        recorder.beginRun(CopilotDiagnosticRecorder.Transport.HTTP);

        assertTrue(Files.size(file) < 1024);
        assertTrue(Files.readString(file).contains("recent"));
    }

    @Test
    void exchangeLimitCoversRequestAndResponseTogether() {
        var entries = new java.util.ArrayList<Map<String, Object>>();
        var capture = new CopilotExchangeCapture("run", CopilotDiagnosticRecorder.Transport.HTTP,
                Clock.fixed(NOW, ZoneOffset.UTC), entries::add, 5);
        capture.record(CopilotDiagnosticRecorder.EventType.REQUEST_BODY, Map.of("payloadText", "abc"));
        capture.completeRequest();
        capture.record(CopilotDiagnosticRecorder.EventType.RESPONSE_HEADERS, Map.of());
        capture.record(CopilotDiagnosticRecorder.EventType.RESPONSE_BODY, Map.of("payloadText", "def"));
        capture.finish(CopilotDiagnosticRecorder.Status.SUCCEEDED);

        assertEquals("abc", entries.getFirst().get("body"));
        assertEquals("de", entries.getLast().get("body"));
        assertEquals(true, entries.getLast().get("truncated"));
        assertEquals(false, entries.getLast().get("complete"));
    }

    @Test
    void exchangeLogStoresJsonBodiesAsValuesAndPreservesEscapedContent() throws Exception {
        var properties = enabledProperties();
        properties.getDiagnostics().setExchangeEnabled(true);
        var recorder = new CopilotDiagnosticRecorder(properties, tempDir, Clock.fixed(NOW, ZoneOffset.UTC));
        var run = recorder.beginRun(CopilotDiagnosticRecorder.Transport.HTTP);
        String request = "{\n  \"prompt\": \"[{\\\"content\\\":\\\"line\\\\nnext\\\"}]\"\n}";
        String response = "[{\"answer\":\"hello\"}]";
        run.recordDetail(CopilotDiagnosticRecorder.EventType.REQUEST_BODY, Map.of("payloadText", request));
        run.completeExchangeRequest();
        run.recordDetail(CopilotDiagnosticRecorder.EventType.RESPONSE_HEADERS, Map.of());
        run.recordDetail(CopilotDiagnosticRecorder.EventType.RESPONSE_BODY, Map.of("payloadText", response));
        run.record(CopilotDiagnosticRecorder.EventType.TERMINAL,
                CopilotDiagnosticRecorder.Status.SUCCEEDED, 0, 0, 0, null);

        var lines = Files.readAllLines(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl"));
        assertEquals(2, lines.size());
        var json = new ObjectMapper();
        assertTrue(json.readTree(lines.getFirst()).path("body").path("prompt").isArray());
        assertEquals("line\nnext", json.readTree(lines.getFirst()).path("body")
                .path("prompt").get(0).path("content").asText());
        assertEquals(json.readTree(response), json.readTree(lines.getLast()).get("body"));
        assertTrue(lines.getFirst().contains("\"body\":{\"prompt\":"));
    }

    @Test
    void exchangeLogRedactsSensitiveValuesByDefault() throws Exception {
        var properties = enabledProperties();
        properties.getDiagnostics().setExchangeEnabled(true);
        var run = new CopilotDiagnosticRecorder(properties, tempDir, Clock.fixed(NOW, ZoneOffset.UTC))
                .beginRun(CopilotDiagnosticRecorder.Transport.HTTP);
        String githubToken = "github_pat_PLACEHOLDEREXAMPLEVALUENOTAREALKEY";
        run.recordDetail(CopilotDiagnosticRecorder.EventType.REQUEST_BODY,
                Map.of("payloadText", "{\"access_token\":\"opaque-secret-value-123\","
                        + "\"message\":\"" + githubToken + "\"}"));
        run.completeExchangeRequest();
        run.record(CopilotDiagnosticRecorder.EventType.TERMINAL,
                CopilotDiagnosticRecorder.Status.SUCCEEDED, 0, 0, 0, null);

        String output = Files.readString(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl"));
        assertFalse(output.contains("opaque-secret-value-123"), output);
        assertFalse(output.contains(githubToken), output);
        assertTrue(output.contains("\"access_token\":\"[redacted]\""), output);
    }

    @Test
    void redactedDiagnosticJsonRemainsValidWithAuthorizationArraysAndSessionTokens() throws Exception {
        var properties = enabledProperties();
        properties.getDiagnostics().setExchangeEnabled(true);
        properties.getDiagnostics().setRawEnabled(true);
        var run = new CopilotDiagnosticRecorder(properties, tempDir, Clock.fixed(NOW, ZoneOffset.UTC))
                .beginRun(CopilotDiagnosticRecorder.Transport.HTTP);
        var json = new ObjectMapper();
        run.recordDetail(CopilotDiagnosticRecorder.EventType.REQUEST_HEADERS,
                Map.of("headers", Map.of("authorization", java.util.List.of("Bearer PLACEHOLDEREXAMPLEVALUE"))));
        run.recordDetail(CopilotDiagnosticRecorder.EventType.REQUEST_BODY,
                Map.of("payloadText", "{\"session_token\":\"opaque-session-value\","
                        + "\"message\":\"normal \\\"quoted\\\" text\","
                        + "\"nested\":{\"session_token\":\"another-session-value\"},"
                        + "\"encoded\":\"{\\\"session_token\\\":\\\"encoded-session-value\\\"}\"}"));
        run.completeExchangeRequest();
        run.recordDetail(CopilotDiagnosticRecorder.EventType.RESPONSE_HEADERS, Map.of());
        run.recordDetail(CopilotDiagnosticRecorder.EventType.RESPONSE_BODY,
                Map.of("payloadText", "{\"session_token\":\"response-session-value\"}"));
        run.record(CopilotDiagnosticRecorder.EventType.TERMINAL,
                CopilotDiagnosticRecorder.Status.SUCCEEDED, 0, 0, 0, null);

        for (String file : java.util.List.of("copilot-raw.jsonl", "copilot-exchanges.jsonl")) {
            var lines = Files.readAllLines(tempDir.resolve("copilot-diagnostics").resolve(file));
            for (String line : lines) {
                json.readTree(line);
                assertFalse(line.contains("PLACEHOLDEREXAMPLEVALUE"));
                assertFalse(line.contains("opaque-session-value"));
                assertFalse(line.contains("another-session-value"));
                assertFalse(line.contains("response-session-value"));
                assertFalse(line.contains("encoded-session-value"));
            }
        }
        var lines = Files.readAllLines(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl"));
        var request = json.readTree(lines.getFirst());
        assertEquals("[redacted]", request.path("headers").path("headers").path("authorization").asText());
        assertEquals("[redacted]", request.path("body").path("session_token").asText());
        assertEquals("normal \"quoted\" text", request.path("body").path("message").asText());
        assertEquals("[redacted]", json.readTree(lines.getLast()).path("body").path("session_token").asText());
    }

    @Test
    void exchangeLogCanIncludeSensitiveValuesWhenExplicitlyEnabled() throws Exception {
        var properties = enabledProperties();
        properties.getDiagnostics().setExchangeEnabled(true);
        String githubToken = "github_pat_PLACEHOLDEREXAMPLEVALUENOTAREALKEY";
        var run = new CopilotDiagnosticRecorder(properties, tempDir, Clock.fixed(NOW, ZoneOffset.UTC), true)
                .beginRun(CopilotDiagnosticRecorder.Transport.HTTP);
        String request = "{\"access_token\":\"opaque-secret-value-123\",\"session_token\":\"session-plain\","
                + "\"message\":\"" + githubToken + "\"}";
        run.recordDetail(CopilotDiagnosticRecorder.EventType.REQUEST_BODY, Map.of("payloadText", request));
        run.completeExchangeRequest();
        run.record(CopilotDiagnosticRecorder.EventType.TERMINAL,
                CopilotDiagnosticRecorder.Status.SUCCEEDED, 0, 0, 0, null);

        String output = Files.readString(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl"));
        assertTrue(output.contains("opaque-secret-value-123"), output);
        assertTrue(output.contains(githubToken), output);
        assertTrue(output.contains("session-plain"), output);
        for (String line : Files.readAllLines(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl"))) {
            new ObjectMapper().readTree(line);
        }
    }

    @Test
    void nestedJsonStringsInRequestsAndResponsesAreExpanded() throws Exception {
        var properties = enabledProperties();
        properties.getDiagnostics().setExchangeEnabled(true);
        var run = new CopilotDiagnosticRecorder(properties, tempDir, Clock.fixed(NOW, ZoneOffset.UTC))
                .beginRun(CopilotDiagnosticRecorder.Transport.HTTP);
        var json = new ObjectMapper();
        String prompt = "[{\"toolCalls\":[{\"arguments\":\"{\\\"query\\\":\\\"weather\\\"}\"}],"
                + "\"content\":\"quote: \\\"hi\\\"\\nnext\"}]";
        String request = json.writeValueAsString(Map.of("prompt", prompt, "plain", "true",
                "malformed", "{\"broken\":", "encrypted_content", "{\"opaque\":1}"));
        String response = json.writeValueAsString(Map.of("output",
                "[{\"response\":\"{\\\"items\\\":[1,2]}\"}]"));
        run.recordDetail(CopilotDiagnosticRecorder.EventType.REQUEST_BODY, Map.of("payloadText", request));
        run.completeExchangeRequest();
        run.recordDetail(CopilotDiagnosticRecorder.EventType.RESPONSE_HEADERS, Map.of());
        run.recordDetail(CopilotDiagnosticRecorder.EventType.RESPONSE_BODY, Map.of("payloadText", response));
        run.record(CopilotDiagnosticRecorder.EventType.TERMINAL,
                CopilotDiagnosticRecorder.Status.SUCCEEDED, 0, 0, 0, null);

        var lines = Files.readAllLines(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl"));
        var req = json.readTree(lines.getFirst()).path("body");
        var res = json.readTree(lines.getLast()).path("body");
        assertTrue(req.path("prompt").isArray());
        assertTrue(res.path("output").isArray());
        assertEquals("weather", req.path("prompt").get(0).path("toolCalls").get(0).path("arguments").path("query").asText());
        assertEquals("quote: \"hi\"\nnext", req.path("prompt").get(0).path("content").asText());
        assertEquals("true", req.path("plain").asText());
        assertEquals("{\"broken\":", req.path("malformed").asText());
        assertEquals("{\"opaque\":1}", req.path("encrypted_content").asText());
        assertEquals(2, res.path("output").get(0).path("response").path("items").get(1).asInt());
    }

    @Test
    void invalidAndTruncatedBodiesRemainStrings() throws Exception {
        var entries = new java.util.ArrayList<Map<String, Object>>();
        var capture = new CopilotExchangeCapture("run", CopilotDiagnosticRecorder.Transport.HTTP,
                Clock.fixed(NOW, ZoneOffset.UTC), entries::add, 2);
        capture.record(CopilotDiagnosticRecorder.EventType.REQUEST_BODY, Map.of("payloadText", "{}x"));
        capture.completeRequest();
        capture.record(CopilotDiagnosticRecorder.EventType.RESPONSE_HEADERS, Map.of());
        capture.finish(CopilotDiagnosticRecorder.Status.SUCCEEDED);
        assertEquals("{}", entries.getFirst().get("body"));
        assertEquals(true, entries.getFirst().get("truncated"));

        var properties = enabledProperties();
        properties.getDiagnostics().setExchangeEnabled(true);
        var run = new CopilotDiagnosticRecorder(properties, tempDir, Clock.fixed(NOW, ZoneOffset.UTC))
                .beginRun(CopilotDiagnosticRecorder.Transport.HTTP);
        run.recordDetail(CopilotDiagnosticRecorder.EventType.REQUEST_BODY, Map.of("payloadText", "{\"x\":1} trailing"));
        run.completeExchangeRequest();
        run.record(CopilotDiagnosticRecorder.EventType.TERMINAL,
                CopilotDiagnosticRecorder.Status.FAILED, 0, 0, 0, null);
        var line = Files.readAllLines(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl")).getFirst();
        assertEquals("{\"x\":1} trailing", new ObjectMapper().readTree(line).get("body").asText());
    }

    @Test
    void largeJsonBodiesAreNotLimitedByJacksonStringDefaults() throws Exception {
        var properties = enabledProperties();
        properties.getDiagnostics().setExchangeEnabled(true);
        var run = new CopilotDiagnosticRecorder(properties, tempDir, Clock.fixed(NOW, ZoneOffset.UTC))
                .beginRun(CopilotDiagnosticRecorder.Transport.HTTP);
        String payload = "{\"data\":\"" + "x".repeat(21 * 1024 * 1024) + "\"}";
        run.recordDetail(CopilotDiagnosticRecorder.EventType.REQUEST_BODY, Map.of("payloadText", payload));
        run.completeExchangeRequest();
        run.record(CopilotDiagnosticRecorder.EventType.TERMINAL,
                CopilotDiagnosticRecorder.Status.FAILED, 0, 0, 0, null);

        var line = Files.readAllLines(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl")).getFirst();
        assertTrue(line.contains("\"body\":{\"data\":\""));
        assertTrue(line.contains("x".repeat(21 * 1024 * 1024)));
    }

    @Test
    void oversizedSseTerminalEventRetainsItsPrefix() {
        var entries = new java.util.ArrayList<Map<String, Object>>();
        var capture = new CopilotExchangeCapture("run", CopilotDiagnosticRecorder.Transport.HTTP,
                Clock.fixed(NOW, ZoneOffset.UTC), entries::add, 60);
        capture.completeRequest();
        capture.record(CopilotDiagnosticRecorder.EventType.RESPONSE_HEADERS,
                Map.of("headers", Map.of("Content-Type", "text/event-stream")));
        String terminal = "{\"type\":\"response.completed\",\"data\":\"" + "x".repeat(100) + "\"}";
        capture.record(CopilotDiagnosticRecorder.EventType.RESPONSE_BODY, Map.of("payloadText", "data: " + terminal + "\n\n"));
        capture.finish(CopilotDiagnosticRecorder.Status.SUCCEEDED);

        assertTrue(((String) entries.getLast().get("body")).startsWith("{\"type\":\"response.completed\""));
        assertTrue(terminal.startsWith((String) entries.getLast().get("body")));
        assertEquals(true, entries.getLast().get("truncated"));
        assertEquals(false, entries.getLast().get("complete"));
    }

    @Test
    void cancelledSseResponseIsNotComplete() {
        var entries = new java.util.ArrayList<Map<String, Object>>();
        var capture = new CopilotExchangeCapture("run", CopilotDiagnosticRecorder.Transport.HTTP,
                Clock.fixed(NOW, ZoneOffset.UTC), entries::add, 100);
        capture.completeRequest();
        capture.record(CopilotDiagnosticRecorder.EventType.RESPONSE_HEADERS,
                Map.of("headers", Map.of("Content-Type", "text/event-stream")));
        capture.record(CopilotDiagnosticRecorder.EventType.RESPONSE_BODY,
                Map.of("payloadText", "data: {\"type\":\"response.completed\"}"));
        capture.finish(CopilotDiagnosticRecorder.Status.CANCELLED);

        assertEquals(false, entries.getLast().get("complete"));
        assertEquals("CANCELLED", entries.getLast().get("status"));
    }

    @Test
    void ambiguousWebSocketResponsesKeepConservativeBudgetUntilAllFinish() {
        var entries = new java.util.ArrayList<Map<String, Object>>();
        var capture = new CopilotExchangeCapture("run", CopilotDiagnosticRecorder.Transport.WEBSOCKET,
                Clock.fixed(NOW, ZoneOffset.UTC), entries::add, 80);
        capture.record(CopilotDiagnosticRecorder.EventType.REQUEST_BODY, Map.of("payloadText", "a".repeat(50)));
        capture.record(CopilotDiagnosticRecorder.EventType.REQUEST_BODY, Map.of("payloadText", "b"));
        String terminal = "{\"type\":\"response.completed\",\"data\":\"xxxxxxxxxxxxxxxxxxxx\"}";
        capture.record(CopilotDiagnosticRecorder.EventType.RESPONSE_BODY, Map.of("payloadText", terminal));
        capture.record(CopilotDiagnosticRecorder.EventType.RESPONSE_BODY, Map.of("payloadText", terminal));

        assertEquals(30, ((String) entries.getLast().get("body")).getBytes(StandardCharsets.UTF_8).length);
        assertEquals(true, entries.getLast().get("truncated"));
    }

    @Test
    void websocketFailureEventsAreNotMarkedSuccessful() {
        var entries = new java.util.ArrayList<Map<String, Object>>();
        var capture = new CopilotExchangeCapture("run", CopilotDiagnosticRecorder.Transport.WEBSOCKET,
                Clock.fixed(NOW, ZoneOffset.UTC), entries::add, 100);
        capture.record(CopilotDiagnosticRecorder.EventType.REQUEST_BODY, Map.of("payloadText", "{}"));
        capture.record(CopilotDiagnosticRecorder.EventType.RESPONSE_BODY,
                Map.of("payloadText", "{\"type\":\"response.failed\"}"));

        assertEquals("FAILED", entries.getLast().get("status"));
    }

    @Test
    void exchangeLogContinuesAfterRawChunkLogReachesItsLimit() throws IOException {
        var properties = enabledProperties();
        properties.getDiagnostics().setRawEnabled(true);
        properties.getDiagnostics().setExchangeEnabled(true);
        properties.getDiagnostics().setMaxBytesPerRun(1_200);
        var recorder = new CopilotDiagnosticRecorder(properties, tempDir, Clock.fixed(NOW, ZoneOffset.UTC));
        var run = recorder.beginRun(CopilotDiagnosticRecorder.Transport.HTTP);

        run.recordDetail(CopilotDiagnosticRecorder.EventType.REQUEST_BODY, Map.of("payloadText", "x".repeat(1_500)));
        run.completeExchangeRequest();
        run.recordDetail(CopilotDiagnosticRecorder.EventType.RESPONSE_HEADERS, Map.of());
        run.recordDetail(CopilotDiagnosticRecorder.EventType.RESPONSE_BODY, Map.of("payloadText", "final response"));
        run.record(CopilotDiagnosticRecorder.EventType.TERMINAL,
                CopilotDiagnosticRecorder.Status.SUCCEEDED, 1_500, 14, 1, null);

        String raw = Files.readString(tempDir.resolve("copilot-diagnostics/copilot-raw.jsonl"));
        String exchange = Files.readString(tempDir.resolve("copilot-diagnostics/copilot-exchanges.jsonl"));
        assertTrue(raw.contains("\"rawDataTruncated\":true"));
        assertTrue(exchange.contains("x".repeat(1_500)));
        assertTrue(exchange.contains("final response"));
    }

    @Test
    void rawDiagnosticsCanBeEnabledWithTheDocumentedEnvironmentVariable() {
        var env = new SystemEnvironmentPropertySource("systemEnvironment", Map.of(
                "MATECLAW_COPILOT_DIAGNOSTICS_ENABLED", "true",
                "MATECLAW_COPILOT_DIAGNOSTICS_RAW_ENABLED", "true",
                "MATECLAW_COPILOT_DIAGNOSTICS_EXCHANGE_ENABLED", "true"));
        var properties = new Binder(ConfigurationPropertySources.from(env))
                .bind("mateclaw.copilot", Bindable.of(CopilotProperties.class)).get();
        assertTrue(properties.getDiagnostics().isEnabled());
        assertTrue(properties.getDiagnostics().isRawEnabled());
        assertTrue(properties.getDiagnostics().isExchangeEnabled());
    }

    private static CopilotProperties enabledProperties() {
        CopilotProperties properties = new CopilotProperties();
        properties.getDiagnostics().setEnabled(true);
        return properties;
    }
}
