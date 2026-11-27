package vip.mate.llm.copilot;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.util.RawValue;
import java.io.StringWriter;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

final class CopilotExchangeCapture {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_BODY_BYTES = 100 * 1024 * 1024;
    private static final int MAX_EMBEDDED_JSON_DEPTH = 16;
    private static final JsonFactory BODY_JSON = JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxStringLength(MAX_BODY_BYTES).build())
            .build();
    private final String runId;
    private final String copilotSessionId;
    private final CopilotDiagnosticRecorder.Transport transport;
    private final Clock clock;
    private final Consumer<Map<String, Object>> writer;
    private final int maxBodyBytes;
    private Map<String, ?> requestHeaders = Map.of();
    private Map<String, ?> responseHeaders = Map.of();
    private String exchangeId = UUID.randomUUID().toString();
    private final LimitedText request;
    private final LimitedText response;
    private final StringBuilder sseLine = new StringBuilder();
    private final StringBuilder sseData = new StringBuilder();
    private boolean requestWritten;
    private boolean requestComplete;
    private boolean responseWritten;
    private boolean sse;
    private boolean sseLineTruncated;
    private boolean sseEventTruncated;
    private int sseLineBytes;
    private int sseDataBytes;
    private String terminalEvent;
    private boolean terminalEventTruncated;
    private boolean responseIncomplete;
    private boolean responseReceived;
    private boolean finished;
    private final ArrayDeque<WsRequest> wsPending = new ArrayDeque<>();
    private boolean wsAmbiguous;
    private int wsMaxRequestBytes;

    CopilotExchangeCapture(String runId, CopilotDiagnosticRecorder.Transport transport,
            Clock clock, Consumer<Map<String, Object>> writer) {
        this(runId, null, transport, clock, writer, MAX_BODY_BYTES);
    }

    CopilotExchangeCapture(String runId, CopilotDiagnosticRecorder.Transport transport,
            Clock clock, Consumer<Map<String, Object>> writer, int maxBodyBytes) {
        this(runId, null, transport, clock, writer, maxBodyBytes);
    }

    CopilotExchangeCapture(String runId, String copilotSessionId,
            CopilotDiagnosticRecorder.Transport transport, Clock clock,
            Consumer<Map<String, Object>> writer) {
        this(runId, copilotSessionId, transport, clock, writer, MAX_BODY_BYTES);
    }

    private CopilotExchangeCapture(String runId, String copilotSessionId,
            CopilotDiagnosticRecorder.Transport transport, Clock clock,
            Consumer<Map<String, Object>> writer, int maxBodyBytes) {
        this.runId = runId;
        this.copilotSessionId = copilotSessionId;
        this.transport = transport;
        this.clock = clock;
        this.writer = writer;
        this.maxBodyBytes = maxBodyBytes;
        this.request = new LimitedText(maxBodyBytes);
        this.response = new LimitedText(maxBodyBytes);
    }

    void record(CopilotDiagnosticRecorder.EventType event, Map<String, ?> detail) {
        if (finished) return;
        if (transport == CopilotDiagnosticRecorder.Transport.WEBSOCKET) {
            recordWebSocket(event, detail);
            return;
        }
        switch (event) {
            case REQUEST_HEADERS -> requestHeaders = detail;
            case RESPONSE_HEADERS -> {
                responseHeaders = detail;
                responseReceived = true;
                sse = isEventStream(detail.get("headers"));
                writeRequest(true);
            }
            case REQUEST_BODY -> {
                String text = text(detail);
                if (text != null) {
                    request.append(text);
                }
            }
            case RESPONSE_BODY -> {
                String text = text(detail);
                if (text != null) {
                    if (sse) acceptSse(text);
                    else response.append(text);
                }
            }
            default -> { }
        }
    }

    void finish(CopilotDiagnosticRecorder.Status status) {
        if (finished) return;
        finished = true;
        if (transport == CopilotDiagnosticRecorder.Transport.WEBSOCKET) {
            while (!wsPending.isEmpty()) {
                WsRequest pending = wsPending.removeFirst();
                write(pending.id, "RESPONSE", responseHeaders, new LimitedText(0), status.name(), false);
            }
            return;
        }
        writeRequest(status == CopilotDiagnosticRecorder.Status.SUCCEEDED);
        if (transport == CopilotDiagnosticRecorder.Transport.HTTP && sse) {
            finishSse();
            if (terminalEvent != null) response.append(terminalEvent);
            response.truncated |= terminalEventTruncated;
            writeResponse(status.name(), status != CopilotDiagnosticRecorder.Status.CANCELLED
                    && !responseIncomplete && terminalEvent != null && !response.truncated);
        } else if (!responseWritten) {
            if (responseIncomplete || !responseReceived || status == CopilotDiagnosticRecorder.Status.CANCELLED) {
                response.clear();
            }
            writeResponse(status.name(), transport == CopilotDiagnosticRecorder.Transport.HTTP
                    && responseReceived && !responseIncomplete
                    && status != CopilotDiagnosticRecorder.Status.CANCELLED && !response.truncated);
        }
    }

    void incompleteResponse() {
        responseIncomplete = true;
    }

    void completeRequest() {
        requestComplete = true;
    }

    private void writeRequest(boolean complete) {
        if (requestWritten) return;
        write("REQUEST", requestHeaders, request, null, complete && requestComplete && !request.truncated);
        response.limit = Math.max(0, maxBodyBytes - request.bytes);
        requestWritten = true;
    }

    private void writeResponse(String status, boolean complete) {
        if (responseWritten) return;
        write("RESPONSE", responseHeaders, response, status, complete && !response.truncated);
        responseWritten = true;
    }

    private void write(String type, Map<String, ?> headers, LimitedText body, String status, boolean complete) {
        write(exchangeId, type, headers, body, status, complete);
    }

    private void write(String id, String type, Map<String, ?> headers, LimitedText body, String status, boolean complete) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("timestamp", clock.instant().toString());
        entry.put("runId", runId);
        entry.put("copilotSessionId", copilotSessionId);
        entry.put("exchangeId", id);
        entry.put("transport", transport);
        entry.put("eventType", type);
        entry.put("headers", headers);
        entry.put("body", jsonBody(body));
        entry.put("complete", complete);
        entry.put("truncated", body.truncated);
        if (status != null) entry.put("status", status);
        writer.accept(entry);
    }

    private static Object jsonBody(LimitedText body) {
        String text = body.value.toString();
        if (body.truncated) return text;
        String expanded = expandJson(text, 0, false);
        return expanded == null ? text : new RawValue(expanded);
    }

    private static String expandJson(String text, int depth, boolean requireContainer) {
        try (var parser = BODY_JSON.createParser(text);
                var output = new StringWriter();
                var generator = BODY_JSON.createGenerator(output)) {
            JsonToken token = parser.nextToken();
            if (token == null || (requireContainer && token != JsonToken.START_OBJECT
                    && token != JsonToken.START_ARRAY)) return null;
            int nesting = 0;
            do {
                if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY) nesting++;
                if (token == JsonToken.END_OBJECT || token == JsonToken.END_ARRAY) nesting--;
                if (token == JsonToken.VALUE_STRING) {
                    String value = parser.getText();
                    String stripped = value.stripLeading();
                    String nested = null;
                    if (depth < MAX_EMBEDDED_JSON_DEPTH && !"encrypted_content".equals(parser.currentName())
                            && (stripped.startsWith("{") || stripped.startsWith("["))) {
                        nested = expandJson(value, depth + 1, true);
                    }
                    if (nested == null) generator.writeString(value);
                    else generator.writeRawValue(nested);
                } else if (token == JsonToken.VALUE_NUMBER_INT || token == JsonToken.VALUE_NUMBER_FLOAT) {
                    generator.writeNumber(parser.getText());
                } else {
                    generator.copyCurrentEvent(parser);
                }
                if (nesting == 0) break;
                token = parser.nextToken();
            } while (token != null);
            if (nesting != 0 || parser.nextToken() != null) return null;
            generator.flush();
            return output.toString();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String text(Map<String, ?> detail) {
        Object value = detail.get("payloadText");
        return value instanceof String s ? s : null;
    }

    private void recordWebSocket(CopilotDiagnosticRecorder.EventType event, Map<String, ?> detail) {
        if (event == CopilotDiagnosticRecorder.EventType.REQUEST_HEADERS) {
            requestHeaders = detail;
        } else if (event == CopilotDiagnosticRecorder.EventType.REQUEST_BODY) {
            String text = text(detail);
            if (text != null && isIntermediateInput(text)) return;
            LimitedText body = new LimitedText(maxBodyBytes);
            if (text == null) body.truncated = true;
            else body.append(text);
            WsRequest pending = new WsRequest(UUID.randomUUID().toString(), body.bytes);
            if (!wsPending.isEmpty()) wsAmbiguous = true;
            wsPending.addLast(pending);
            wsMaxRequestBytes = Math.max(wsMaxRequestBytes, body.bytes);
            write(pending.id, "REQUEST", requestHeaders, body, null, !body.truncated);
        } else if (event == CopilotDiagnosticRecorder.EventType.RESPONSE_BODY) {
            String text = text(detail);
            if (text == null || !isTerminalEvent(text)) return;
            int limit = maxBodyBytes - wsMaxRequestBytes;
            LimitedText body = new LimitedText(limit);
            body.append(text);
            String id = !wsAmbiguous && wsPending.size() == 1 ? wsPending.peekFirst().id : null;
            if (!wsPending.isEmpty()) wsPending.removeFirst();
            if (wsPending.isEmpty()) {
                wsAmbiguous = false;
                wsMaxRequestBytes = 0;
            }
            String type = eventType(text);
            String status = type.equals("response.completed") ? "SUCCEEDED" : "FAILED";
            write(id, "RESPONSE", responseHeaders, body, status, !body.truncated);
        }
    }

    private record WsRequest(String id, int requestBytes) { }

    private static boolean isIntermediateInput(String text) {
        String type = eventType(text);
        return type.endsWith(".delta") || type.endsWith(".append");
    }

    private static boolean isEventStream(Object headers) {
        if (!(headers instanceof Map<?, ?> map)) return false;
        return map.entrySet().stream().anyMatch(entry ->
                "content-type".equalsIgnoreCase(String.valueOf(entry.getKey()))
                        && String.valueOf(entry.getValue()).toLowerCase(java.util.Locale.ROOT)
                                .contains("text/event-stream"));
    }

    private void acceptSse(String chunk) {
        for (int i = 0; i < chunk.length(); i++) {
            char c = chunk.charAt(i);
            if (c == '\n') {
                String line = sseLine.toString();
                if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
                if (line.isEmpty()) {
                    finishSseEvent();
                } else if (line.startsWith("data:")) {
                    if (sseData.length() > 0) {
                        sseData.append('\n');
                        sseDataBytes++;
                    }
                    String data = line.substring(5);
                    if (data.startsWith(" ")) data = data.substring(1);
                    int dataBytes = utf8Length(data);
                    if ((long) sseDataBytes + dataBytes <= maxBodyBytes) {
                        sseData.append(data);
                        sseDataBytes += dataBytes;
                    } else {
                        LimitedText remaining = new LimitedText(maxBodyBytes - sseDataBytes);
                        remaining.append(data);
                        sseData.append(remaining.value);
                        sseDataBytes += remaining.bytes;
                        sseEventTruncated = true;
                    }
                }
                sseEventTruncated |= sseLineTruncated;
                sseLine.setLength(0);
                sseLineBytes = 0;
                sseLineTruncated = false;
            } else {
                int bytes = utf8CharBytes(c);
                if ((long) sseLineBytes + bytes <= maxBodyBytes) {
                    sseLine.append(c);
                    sseLineBytes += bytes;
                } else {
                    sseLineTruncated = true;
                }
            }
        }
    }

    private void finishSse() {
        if (!sseLine.isEmpty()) acceptSse("\n");
        if (!sseData.isEmpty() || sseEventTruncated) finishSseEvent();
    }

    private void finishSseEvent() {
        String data = sseData.toString();
        if (sseEventTruncated && isTerminalType(partialEventType(data))) {
            terminalEvent = data;
            terminalEventTruncated = true;
        } else if (!sseEventTruncated && isTerminalEvent(data)) {
            terminalEvent = data;
            terminalEventTruncated = false;
        }
        sseData.setLength(0);
        sseDataBytes = 0;
        sseEventTruncated = false;
    }

    private static boolean isTerminalEvent(String text) {
        return isTerminalType(eventType(text));
    }

    private static boolean isTerminalType(String type) {
        return type.equals("response.completed") || type.equals("response.failed")
                || type.equals("response.incomplete") || type.equals("error");
    }

    private static String partialEventType(String text) {
        try (var parser = JSON.createParser(text)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) return "";
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (parser.currentToken() != JsonToken.FIELD_NAME) return "";
                String name = parser.currentName();
                JsonToken value = parser.nextToken();
                if ("type".equals(name) && value == JsonToken.VALUE_STRING) return parser.getText();
                parser.skipChildren();
            }
        } catch (Exception ignored) {
            return "";
        }
        return "";
    }

    private static String eventType(String text) {
        try (var parser = JSON.createParser(text)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) return "";
            String type = "";
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (parser.currentToken() != JsonToken.FIELD_NAME) return "";
                String name = parser.currentName();
                JsonToken value = parser.nextToken();
                if ("type".equals(name) && value == JsonToken.VALUE_STRING) type = parser.getText();
                else parser.skipChildren();
            }
            return parser.nextToken() == null ? type : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private static final class LimitedText {
        private final StringBuilder value = new StringBuilder();
        private int limit;
        private int bytes;
        private boolean truncated;

        LimitedText(int limit) {
            this.limit = limit;
        }

        void append(String text) {
            if (truncated || text.isEmpty()) return;
            int end = 0;
            while (end < text.length()) {
                int point = text.codePointAt(end);
                int width = point <= 0x7f ? 1 : point <= 0x7ff ? 2 : point <= 0xffff ? 3 : 4;
                if ((long) bytes + width > limit) {
                    truncated = true;
                    break;
                }
                bytes += width;
                end += Character.charCount(point);
            }
            value.append(text, 0, end);
        }

        void clear() {
            value.setLength(0);
            bytes = 0;
            truncated = false;
        }
    }

    private static int utf8Length(String text) {
        int bytes = 0;
        for (int i = 0; i < text.length(); i++) bytes += utf8CharBytes(text.charAt(i));
        return bytes;
    }

    private static int utf8CharBytes(char c) {
        return c <= 0x7f ? 1 : c <= 0x7ff ? 2 : Character.isHighSurrogate(c) ? 4
                : Character.isLowSurrogate(c) ? 0 : 3;
    }
}
