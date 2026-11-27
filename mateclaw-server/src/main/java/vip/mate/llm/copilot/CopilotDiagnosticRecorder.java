package vip.mate.llm.copilot;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.StringWriter;
import java.io.BufferedWriter;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import vip.mate.common.text.SecretRedactor;

@Component
public final class CopilotDiagnosticRecorder {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonFactory REDACTION_JSON = JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxStringLength(Integer.MAX_VALUE).build())
            .build();
    private static final Logger LOG = LoggerFactory.getLogger(CopilotDiagnosticRecorder.class);
    private static final long TERMINAL_RESERVE_BYTES = 512;
    private static final String RAW_FILE_NAME = "copilot-raw.jsonl";
    static final String EXCHANGE_FILE_NAME = "copilot-exchanges.jsonl";
    private static final Object RAW_FILE_LOCK = new Object();
    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rw-------");

    private final CopilotProperties properties;
    private final Path directory;
    private final Clock clock;
    private final DiagnosticWriter writer;
    private final boolean sensitiveInfoEnabled;
    private Instant lastRawCleanup;

    @Autowired
    public CopilotDiagnosticRecorder(
            CopilotProperties properties,
            @Value("${MATECLAW_LOG_SENSITIVE_INFO:false}") boolean sensitiveInfoEnabled) {
        this(properties, resolveLogHome(), Clock.systemUTC(),
                (path, line) -> append(path, line, path.getFileName().toString().equals(RAW_FILE_NAME)),
                sensitiveInfoEnabled);
    }

    CopilotDiagnosticRecorder(CopilotProperties properties, Path logHome, Clock clock) {
        this(properties, logHome, clock,
                (path, line) -> append(path, line, path.getFileName().toString().equals(RAW_FILE_NAME)), false);
    }

    CopilotDiagnosticRecorder(
            CopilotProperties properties, Path logHome, Clock clock, boolean sensitiveInfoEnabled) {
        this(properties, logHome, clock,
                (path, line) -> append(path, line, path.getFileName().toString().equals(RAW_FILE_NAME)),
                sensitiveInfoEnabled);
    }

    CopilotDiagnosticRecorder(
            CopilotProperties properties, Path logHome, Clock clock, DiagnosticWriter writer) {
        this(properties, logHome, clock, writer, false);
    }

    CopilotDiagnosticRecorder(
            CopilotProperties properties,
            Path logHome,
            Clock clock,
            DiagnosticWriter writer,
            boolean sensitiveInfoEnabled) {
        this.properties = properties;
        this.directory = logHome.resolve("copilot-diagnostics");
        this.clock = clock;
        this.writer = writer;
        this.sensitiveInfoEnabled = sensitiveInfoEnabled;
    }

    public Run beginRun(Transport transport) {
        return beginRun(transport, null);
    }

    public Run beginRun(Transport transport, String copilotSessionId) {
        boolean enabled = properties.getDiagnostics().isEnabled();
        boolean rawEnabled = enabled && properties.getDiagnostics().isRawEnabled();
        if (enabled) {
            try {
                removeExpiredFiles();
                pruneRawLog();
            } catch (IOException | RuntimeException failure) {
                logFailure("cleanup", failure);
            }
        }
        String id = UUID.randomUUID().toString();
        long configuredCap = properties.getDiagnostics().getMaxBytesPerRun();
        long byteCap = Math.max(
                0,
                Math.min(configuredCap, CopilotProperties.Diagnostics.MAX_BYTES_PER_RUN));
        return new Run(
                id,
                copilotSessionId,
                transport,
                directory.resolve(rawEnabled ? RAW_FILE_NAME : id + ".jsonl"),
                enabled,
                rawEnabled,
                byteCap,
                clock,
                writer,
                sensitiveInfoEnabled,
                enabled && properties.getDiagnostics().isExchangeEnabled()
                        ? new CopilotExchangeCapture(
                                id, copilotSessionId, transport, clock, this::writeExchange)
                        : null);
    }

    private void removeExpiredFiles() throws IOException {
        if (!Files.isDirectory(directory)) {
            return;
        }
        Instant cutoff = clock.instant()
                .minus(Duration.ofDays(Math.max(
                        0,
                        Math.min(
                                properties.getDiagnostics().getRetentionDays(),
                                CopilotProperties.Diagnostics.MAX_RETENTION_DAYS))));
        try (var files = Files.list(directory)) {
            for (Path file : files.filter(path -> path.getFileName().toString().endsWith(".jsonl")
                    && !path.getFileName().toString().equals(RAW_FILE_NAME)
                    && !path.getFileName().toString().equals(EXCHANGE_FILE_NAME)).toList()) {
                if (Files.getLastModifiedTime(file).toInstant().isBefore(cutoff)) {
                    Files.deleteIfExists(file);
                }
            }
        }
    }

    private static Path resolveLogHome() {
        String configured = System.getenv("MATECLAW_LOG_HOME");
        return configured == null || configured.isBlank()
                ? Path.of("./logs")
                : Path.of(configured);
    }

    private static void append(Path path, byte[] line, boolean raw) throws IOException {
        if (raw) {
            withRawLock(path.getParent(), () -> appendRaw(path, line));
            return;
        }
        Files.createDirectories(path.getParent());
        Files.write(
                path,
                line,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND,
                LinkOption.NOFOLLOW_LINKS);
    }

    private static void appendRaw(Path path, byte[] line) throws IOException {
        ensureOwnerOnlyFile(path);
        Files.write(path, line, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS);
    }

    private static void ensureOwnerOnlyFile(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.createFile(path, PosixFilePermissions.asFileAttribute(OWNER_ONLY));
            } catch (FileAlreadyExistsException ignored) {
                // Another process created it first.
            }
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS).equals(OWNER_ONLY)) {
            throw new IOException("Raw diagnostics file is not owner-only");
        }
    }

    private static void withRawLock(Path directory, IoAction action) throws IOException {
        synchronized (RAW_FILE_LOCK) {
            Files.createDirectories(directory);
            if (!Files.getFileStore(directory).supportsFileAttributeView("posix")) {
                throw new IOException("Raw diagnostics require owner-only POSIX file permissions");
            }
            Path lock = directory.resolve(".copilot-raw.lock");
            ensureOwnerOnlyFile(lock);
            try (var channel = FileChannel.open(lock, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                 var ignored = channel.lock()) {
                action.run();
            }
        }
    }

    private void pruneRawLog() throws IOException {
        synchronized (RAW_FILE_LOCK) {
            Instant now = clock.instant();
            if (lastRawCleanup != null && now.isBefore(lastRawCleanup.plusSeconds(60))) {
                return;
            }
            Instant cutoff = now.minus(Duration.ofDays(Math.max(0,
                    Math.min(properties.getDiagnostics().getRetentionDays(),
                            CopilotProperties.Diagnostics.MAX_RETENTION_DAYS))));
            for (String name : List.of(RAW_FILE_NAME, EXCHANGE_FILE_NAME)) {
                Path file = directory.resolve(name);
                if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                    withRawLock(directory, () -> pruneRawFile(file, cutoff));
                }
            }
            lastRawCleanup = now;
        }
    }

    private static void pruneRawFile(Path file, Instant cutoff) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS).equals(OWNER_ONLY)) {
            throw new IOException("Raw diagnostics file is not owner-only");
        }
        boolean hasExpired = false;
        try (var reader = rawReader(file)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (expiredEntry(line, cutoff)) {
                    hasExpired = true;
                    break;
                }
            }
        }
        if (!hasExpired) {
            return;
        }
        Path temporary = Files.createTempFile(file.getParent(), ".copilot-raw-", ".tmp",
                PosixFilePermissions.asFileAttribute(OWNER_ONLY));
        try {
            try (var reader = rawReader(file);
                 var output = new BufferedWriter(new OutputStreamWriter(
                         Files.newOutputStream(temporary, StandardOpenOption.WRITE,
                                 StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS),
                         StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!expiredEntry(line, cutoff)) {
                        output.write(line);
                        output.newLine();
                    }
                }
            }
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static BufferedReader rawReader(Path file) throws IOException {
        return new BufferedReader(new InputStreamReader(
                Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS), StandardCharsets.UTF_8));
    }

    private void writeExchange(Map<String, Object> entry) {
        try {
            byte[] line = redactSensitiveInfo(JSON.writeValueAsString(entry), sensitiveInfoEnabled)
                    .concat("\n").getBytes(StandardCharsets.UTF_8);
            withRawLock(directory, () -> appendRaw(directory.resolve(EXCHANGE_FILE_NAME), line));
        } catch (IOException | RuntimeException failure) {
            logFailure("exchange write", failure);
        }
    }

    private static boolean expiredEntry(String line, Instant cutoff) {
        try (var parser = JSON.createParser(line)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) return false;
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String name = parser.currentName();
                JsonToken value = parser.nextToken();
                if ("timestamp".equals(name) && value == JsonToken.VALUE_STRING) {
                    return Instant.parse(parser.getText()).isBefore(cutoff);
                }
                parser.skipChildren();
            }
            return false;
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    @FunctionalInterface
    private interface IoAction {
        void run() throws IOException;
    }

    private static String errorCategory(Throwable failure) {
        if (failure == null) {
            return null;
        }
        if (failure instanceof TimeoutException) {
            return "TIMEOUT";
        }
        if (failure instanceof SecurityException) {
            return "AUTH";
        }
        if (failure instanceof IOException) {
            return "TRANSPORT";
        }
        if (failure instanceof CancellationException) {
            return "CANCELLED";
        }
        return "SDK";
    }

    private static void logFailure(String operation, Throwable failure) {
        LOG.warn(
                "Copilot diagnostic {} failed: {}",
                operation,
                failure.getClass().getSimpleName());
    }

    @FunctionalInterface
    interface DiagnosticWriter {
        void write(Path path, byte[] line) throws IOException;
    }

    public enum Transport {
        HTTP,
        WEBSOCKET,
        UNKNOWN
    }

    public enum EventType {
        REQUEST,
        RESPONSE,
        ERROR,
        CANCELLED,
        TERMINAL,
        REQUEST_HEADERS,
        RESPONSE_HEADERS,
        REQUEST_BODY,
        RESPONSE_BODY
    }

    public enum Status {
        STARTED,
        SUCCEEDED,
        FAILED,
        CANCELLED
    }

    public static final class Run {
        private final String id;
        private final String copilotSessionId;
        private final Transport transport;
        private final Path file;
        private final boolean enabled;
        private final boolean rawEnabled;
        private final long maxBytes;
        private final Clock clock;
        private final DiagnosticWriter writer;
        private final boolean sensitiveInfoEnabled;
        private final CopilotExchangeCapture exchange;
        private long bytesWritten;
        private long sequence;
        private boolean terminalWritten;
        private boolean writeFailed;
        private boolean rawDataTruncated;

        private Run(
                String id,
                String copilotSessionId,
                Transport transport,
                Path file,
                boolean enabled,
                boolean rawEnabled,
                long maxBytes,
                Clock clock,
                DiagnosticWriter writer,
                boolean sensitiveInfoEnabled,
                CopilotExchangeCapture exchange) {
            this.id = id;
            this.copilotSessionId = copilotSessionId;
            this.transport = transport == null ? Transport.UNKNOWN : transport;
            this.file = file;
            this.enabled = enabled;
            this.rawEnabled = rawEnabled;
            this.maxBytes = maxBytes;
            this.clock = clock;
            this.writer = writer;
            this.sensitiveInfoEnabled = sensitiveInfoEnabled;
            this.exchange = exchange;
        }

        public String id() {
            return id;
        }

        public boolean rawEnabled() {
            return rawEnabled;
        }

        public boolean captureDetails() {
            return rawEnabled || exchange != null;
        }

        public synchronized void incompleteExchangeResponse() {
            if (exchange != null) exchange.incompleteResponse();
        }

        public synchronized void completeExchangeRequest() {
            if (exchange != null) exchange.completeRequest();
        }

        public synchronized void recordDetail(EventType eventType, Map<String, ?> detail) {
            if (exchange != null) {
                try {
                    exchange.record(eventType, detail);
                } catch (RuntimeException failure) {
                    logFailure("exchange capture", failure);
                }
            }
            if (!rawEnabled || rawDataTruncated) {
                return;
            }
            if (!recordEntry(eventType, Status.STARTED, 0, 0, 0, null, detail)) {
                rawDataTruncated = true;
            }
        }

        public synchronized boolean record(
                EventType eventType,
                Status status,
                long requestBytes,
                long responseBytes,
                long durationMillis,
                Throwable failure) {
            if (eventType == EventType.TERMINAL && exchange != null) {
                try {
                    exchange.finish(status);
                } catch (RuntimeException captureFailure) {
                    logFailure("exchange capture", captureFailure);
                }
            }
            return recordEntry(eventType, status, requestBytes, responseBytes, durationMillis, failure,
                    eventType == EventType.TERMINAL && rawDataTruncated
                            ? Map.of("rawDataTruncated", true) : null);
        }

        private boolean recordEntry(
                EventType eventType, Status status, long requestBytes, long responseBytes,
                long durationMillis, Throwable failure, Map<String, ?> detail) {
            if (!enabled || writeFailed || terminalWritten || eventType == null || status == null) {
                return false;
            }
            DiagnosticEntry entry = new DiagnosticEntry(
                    id,
                    copilotSessionId,
                    sequence + 1,
                    clock.instant().toString(),
                    transport,
                    eventType,
                    status,
                    Math.max(0, requestBytes),
                    Math.max(0, responseBytes),
                    Math.max(0, durationMillis),
                    errorCategory(failure),
                    detail);
            byte[] line;
            try {
                line = redactSensitiveInfo(JSON.writeValueAsString(entry), sensitiveInfoEnabled)
                        .concat("\n").getBytes(StandardCharsets.UTF_8);
            } catch (IOException serializationFailure) {
                writeFailed = true;
                logFailure("serialization", serializationFailure);
                return false;
            }
            boolean terminal = eventType == EventType.TERMINAL;
            long writeLimit = terminal ? maxBytes : Math.max(0, maxBytes - TERMINAL_RESERVE_BYTES);
            if (bytesWritten + line.length > writeLimit) {
                return false;
            }
            try {
                writer.write(file, line);
            } catch (IOException | RuntimeException writeFailure) {
                writeFailed = true;
                logFailure("write", writeFailure);
                return false;
            }
            bytesWritten += line.length;
            sequence++;
            terminalWritten = terminal;
            return true;
        }

        Path file() {
            return file;
        }
    }

    private static String redactSensitiveInfo(String serialized, boolean sensitiveInfoEnabled) throws IOException {
        if (sensitiveInfoEnabled) return serialized;
        return redactJson(serialized, 0);
    }

    private static String redactJson(String serialized, int depth) throws IOException {
        try (var parser = REDACTION_JSON.createParser(serialized);
             var output = new StringWriter();
             var generator = REDACTION_JSON.createGenerator(output)) {
            JsonToken token;
            while ((token = parser.nextToken()) != null) {
                if (token == JsonToken.FIELD_NAME && SecretRedactor.isSensitiveField(parser.currentName())) {
                    generator.writeFieldName(parser.currentName());
                    parser.nextToken();
                    parser.skipChildren();
                    generator.writeString(SecretRedactor.MASK);
                } else if (token == JsonToken.VALUE_STRING) {
                    generator.writeString(redactText(parser.getText(), depth));
                } else {
                    generator.copyCurrentEvent(parser);
                }
            }
            generator.flush();
            return output.toString();
        }
    }

    private static String redactText(String text, int depth) {
        String stripped = text.stripLeading();
        if (stripped.startsWith("{") || stripped.startsWith("[")) {
            if (depth >= 16) return SecretRedactor.MASK;
            try {
                return redactJson(text, depth + 1);
            } catch (IOException ignored) {
                // Incomplete or non-JSON payloads remain text.
            }
        }
        return SecretRedactor.redact(text);
    }

    private record DiagnosticEntry(
            String runId,
            String copilotSessionId,
            long sequence,
            String timestamp,
            Transport transport,
            EventType eventType,
            Status status,
            long requestBytes,
            long responseBytes,
            long durationMillis,
            String errorCategory,
            Map<String, ?> detail) {}
}
