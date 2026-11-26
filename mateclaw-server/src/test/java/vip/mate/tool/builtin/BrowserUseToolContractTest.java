package vip.mate.tool.builtin;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.support.ToolCallbacks;
import vip.mate.agent.AgentToolSet;
import vip.mate.agent.GraphEventPublisher;
import vip.mate.agent.graph.executor.ToolExecutionExecutor;
import vip.mate.tool.guard.ToolGuardResult;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BrowserUseToolContractTest {

    @Test
    void browserErrorsAreReportedAsFailedInNormalAndApprovalReplayEvents() {
        BrowserUseTool tool = new BrowserUseTool(null, null, null, null, null);
        try {
            var executor = new ToolExecutionExecutor(
                    AgentToolSet.fromCallbacks(List.of(), Arrays.asList(ToolCallbacks.from(tool))),
                    (name, args) -> ToolGuardResult.allow(), null, null);
            var call = new AssistantMessage.ToolCall("browser-1", "function", "browser_use",
                    "{\"action\":\"unknown\"}");
            var result = executor.execute(List.of(call), "browser-test", "agent", false, "user", null);
            var completed = result.events().stream()
                    .filter(e -> e.type().equals(GraphEventPublisher.EVENT_TOOL_COMPLETE)).findFirst().orElseThrow();
            assertEquals(false, completed.data().get("success"));
            assertTrue(result.responses().getFirst().responseData().contains("Unknown action"));

            var events = new ArrayList<GraphEventPublisher.GraphEvent>();
            var replay = executor.executePreApproved(call, call.arguments(), events, "browser-test", null);
            assertEquals(false, events.getLast().data().get("success"));
            assertTrue(replay.responseData().contains("Unknown action"));

            var stop = new AssistantMessage.ToolCall("browser-2", "function", "browser_use",
                    "{\"action\":\"stop\"}");
            var success = executor.execute(List.of(stop), "browser-test", "agent", false, "user", null);
            assertEquals(true, success.events().stream()
                    .filter(e -> e.type().equals(GraphEventPublisher.EVENT_TOOL_COMPLETE))
                    .findFirst().orElseThrow().data().get("success"));
        } finally {
            tool.cleanup();
        }
    }

    @Test
    @DisplayName("CDP params are exposed to the model as a structured object")
    void cdpParamsUseStructuredMapSchema() throws NoSuchMethodException {
        Method method = BrowserUseTool.class.getMethod("browser_use",
                String.class, String.class, String.class, String.class, String.class,
                String.class, String.class, Integer.class, String.class, String.class,
                Map.class, String.class, Boolean.class, Integer.class, ToolContext.class);

        assertEquals(Map.class, method.getParameterTypes()[10]);
    }

    @Test
    @DisplayName("Spring AI publishes CDP params as a JSON object schema")
    void generatedToolSchemaUsesObjectParams() {
        BrowserUseTool tool = new BrowserUseTool(null, null, null, null, null);

        String schema = ToolCallbacks.from(tool)[0].getToolDefinition().inputSchema();

        assertTrue(schema.matches("(?s).*\\\"params\\\"\\s*:\\s*\\{.*?\\\"type\\\"\\s*:\\s*\\\"object\\\".*"), schema);
    }
}
