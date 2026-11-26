package vip.mate.tool.builtin;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.support.ToolCallbacks;
import vip.mate.agent.AgentToolSet;
import vip.mate.agent.GraphEventPublisher;
import vip.mate.agent.graph.executor.ToolExecutionExecutor;
import vip.mate.tool.document.GeneratedFileCache;
import vip.mate.tool.document.pdf.MarkdownPdfRenderer;
import vip.mate.tool.guard.ToolGuardResult;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DocumentToolOutcomeTest {
    record Scenario(String name, String arguments) {}

    static Stream<Scenario> failedDocumentCalls() {
        return Stream.of(
                new Scenario("extract_docx_text", "{\"filePath\":\"nonexistent-report.docx\"}"),
                new Scenario("extract_pdf_text", "{\"filePath\":\"nonexistent-report.pdf\"}"),
                new Scenario("extract_document_text", "{\"filePath\":\"nonexistent-report.pdf\"}"),
                new Scenario("renderPdf", "{\"markdown\":\"# report\",\"filename\":\"report\",\"engine\":\"libreoffice\"}"),
                new Scenario("renderPdf", "{\"markdown\":\"\",\"filename\":\"report\"}"),
                new Scenario("renderPdfFromFile", "{\"filePath\":\"nonexistent-report.md\",\"filename\":\"report\"}"));
    }

    @ParameterizedTest
    @MethodSource("failedDocumentCalls")
    void failuresAreNotReportedAsSuccessfulInNormalOrApprovalReplay(Scenario scenario) throws Exception {
        var renderer = mock(MarkdownPdfRenderer.class);
        when(renderer.render(anyString(), anyString(), any())).thenThrow(new IllegalStateException("engine unavailable"));
        var callbacks = new ArrayList<>(Arrays.asList(ToolCallbacks.from(new DocumentExtractTool())));
        callbacks.addAll(Arrays.asList(ToolCallbacks.from(new PdfRenderTool(renderer, mock(GeneratedFileCache.class)))));
        var executor = new ToolExecutionExecutor(AgentToolSet.fromCallbacks(List.of(), callbacks),
                (name, args) -> ToolGuardResult.allow(), null, null);
        var call = new AssistantMessage.ToolCall("document-1", "function", scenario.name(), scenario.arguments());
        var output = executor.execute(List.of(call), "document-test", "agent", false, "user", null);
        var completed = output.events().stream()
                .filter(e -> e.type().equals(GraphEventPublisher.EVENT_TOOL_COMPLETE)).findFirst().orElseThrow();
        assertEquals(false, completed.data().get("success"), scenario.name());
        assertFalse(output.responses().getFirst().responseData().isBlank());

        var events = new ArrayList<GraphEventPublisher.GraphEvent>();
        var replay = executor.executePreApproved(call, call.arguments(), events, "document-test", null);
        assertEquals(false, events.getLast().data().get("success"), scenario.name());
        assertFalse(replay.responseData().isBlank());
    }

    @Test
    void successfulPdfRenderingRemainsSuccessful() throws Exception {
        var renderer = mock(MarkdownPdfRenderer.class);
        when(renderer.render(anyString(), anyString(), any()))
                .thenReturn(new MarkdownPdfRenderer.Result(new byte[]{1, 2}, "html"));
        var cache = mock(GeneratedFileCache.class);
        when(cache.put(any(), anyString(), anyString(), any(ToolContext.class))).thenReturn("file-id");
        when(cache.downloadUrl(eq("file-id"), any())).thenReturn("/generated/file-id");
        var callbacks = Arrays.asList(ToolCallbacks.from(new PdfRenderTool(renderer, cache)));
        var executor = new ToolExecutionExecutor(AgentToolSet.fromCallbacks(List.of(), callbacks),
                (name, args) -> ToolGuardResult.allow(), null, null);
        var call = new AssistantMessage.ToolCall("pdf-1", "function", "renderPdf",
                "{\"markdown\":\"# report\",\"filename\":\"report\",\"engine\":\"html\"}");

        var output = executor.execute(List.of(call), "document-test", "agent", false, "user", null);
        var completed = output.events().stream()
                .filter(e -> e.type().equals(GraphEventPublisher.EVENT_TOOL_COMPLETE)).findFirst().orElseThrow();
        assertEquals(true, completed.data().get("success"));
        assertTrue(output.responses().getFirst().responseData().contains("/generated/file-id"));
    }
}
