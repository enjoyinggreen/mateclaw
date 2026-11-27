package vip.mate.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import com.microsoft.copilot.CopilotSession;
import com.microsoft.copilot.generated.AssistantMessageEvent;
import com.microsoft.copilot.rpc.CreateSessionOptions;
import com.microsoft.copilot.rpc.MessageOptions;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import vip.mate.agent.context.PrefixBudgetPlan;
import vip.mate.agent.context.PrefixBudgetPlanner;
import vip.mate.agent.graph.StateGraphReActAgent;
import vip.mate.agent.graph.plan.StateGraphPlanExecuteAgent;
import vip.mate.agent.model.AgentEntity;
import vip.mate.exception.MateClawException;
import vip.mate.llm.chatmodel.CopilotChatModel;
import vip.mate.llm.chatmodel.CopilotRuntimeManager;
import vip.mate.llm.chatmodel.ProviderChatModelFactory;
import vip.mate.llm.model.ModelConfigEntity;
import vip.mate.llm.model.ModelProviderEntity;
import vip.mate.llm.service.ModelConfigService;
import vip.mate.llm.service.ModelProviderService;
import vip.mate.tool.ToolRegistry;
import vip.mate.tool.disclosure.ToolDisclosureService;

class AgentGraphBuilderCopilotReadinessTest {
    @Test
    void coordinatorCopilotModelReusesAgentSession() {
        AgentGraphBuilder builder = mock(AgentGraphBuilder.class, CALLS_REAL_METHODS);
        var policy = mock(vip.mate.team.service.TeamCoordinatorPolicy.class);
        var factory = mock(ProviderChatModelFactory.class);
        ReflectionTestUtils.setField(builder, "coordinatorPolicy", policy);
        ReflectionTestUtils.setField(builder, "chatModelFactory", factory);
        when(policy.isCoordinator(1L)).thenReturn(true);

        CopilotSession session = mock(CopilotSession.class);
        CopilotRuntimeManager manager = mock(CopilotRuntimeManager.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(manager, "agentSessions", new ConcurrentHashMap<>());
        org.mockito.Mockito.doReturn(CompletableFuture.completedFuture(session))
                .when(manager).createSession(any(CreateSessionOptions.class));
        when(session.on(any())).thenReturn(() -> {});
        AssistantMessageEvent response = new AssistantMessageEvent();
        response.setData(AssistantMessageEvent.AssistantMessageEventData.builder()
                .messageId("message").content("answer").build());
        when(session.sendAndWait(any(MessageOptions.class))).thenReturn(CompletableFuture.completedFuture(response));
        var config = new ModelConfigEntity();
        var retry = org.springframework.retry.support.RetryTemplate.builder().maxAttempts(1).build();
        when(factory.buildFor(config, retry, true)).thenReturn(new CopilotChatModel(manager, "auto"));

        ChatModel model = ReflectionTestUtils.invokeMethod(builder, "buildAgentChatModel", config, retry, 1L);
        model.call(new Prompt("first"));
        model.call(new Prompt("second"));

        verify(manager).createSession(any(CreateSessionOptions.class));
        verify(session, org.mockito.Mockito.never()).close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"react", "plan_execute"})
    void configuredCopilotBuildsTheSelectedAgentThroughThePublicEntryPoint(String agentType) {
        AgentGraphBuilder builder = mock(AgentGraphBuilder.class, CALLS_REAL_METHODS);
        for (var field : AgentGraphBuilder.class.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) && !field.getType().isPrimitive()) {
                ReflectionTestUtils.setField(builder, field.getName(), mock(field.getType()));
            }
        }
        var mcpWorkspaceAccess = (vip.mate.tool.mcp.runtime.McpWorkspaceAccess)
                ReflectionTestUtils.getField(builder, "mcpWorkspaceAccess");
        when(mcpWorkspaceAccess.scope(any(), org.mockito.ArgumentMatchers.nullable(Long.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        AgentEntity entity = new AgentEntity();
        entity.setId(1L);
        entity.setName("Copilot agent");
        entity.setAgentType(agentType);
        entity.setModelName("auto");
        ModelConfigEntity model = new ModelConfigEntity();
        model.setProvider("copilot");
        model.setModelName("auto");
        ModelProviderEntity provider = new ModelProviderEntity();
        provider.setProviderId("copilot");
        provider.setChatModel("CopilotChatModel");

        var tools = AgentToolSet.fromCallbacks(List.of(), List.of());
        var registry = (ToolRegistry) ReflectionTestUtils.getField(builder, "toolRegistry");
        when(registry.getEnabledToolSet()).thenReturn(tools);
        var configService = (ModelConfigService) ReflectionTestUtils.getField(builder, "modelConfigService");
        when(configService.resolveModel("auto")).thenReturn(model);
        var providerService = (ModelProviderService) ReflectionTestUtils.getField(builder, "modelProviderService");
        when(providerService.getProviderConfig("copilot")).thenReturn(provider);
        when(providerService.isProviderConfigured("copilot")).thenReturn(true);
        var budgetPlanner = (PrefixBudgetPlanner) ReflectionTestUtils.getField(builder, "prefixBudgetPlanner");
        when(budgetPlanner.plan(any(), anyInt(), anyInt())).thenReturn(PrefixBudgetPlan.unlimited(16000));
        var disclosure = (ToolDisclosureService) ReflectionTestUtils.getField(builder, "toolDisclosureService");
        when(disclosure.split(any(), anySet(), anySet()))
                .thenReturn(new ToolDisclosureService.ToolDisclosureSplit(List.of(), List.of()));
        var factory = (ProviderChatModelFactory) ReflectionTestUtils.getField(builder, "chatModelFactory");
        CopilotSession session = mock(CopilotSession.class);
        CopilotRuntimeManager manager = mock(CopilotRuntimeManager.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(manager, "agentSessions", new ConcurrentHashMap<>());
        org.mockito.Mockito.doReturn(CompletableFuture.completedFuture(session))
                .when(manager).createSession(any(CreateSessionOptions.class));
        when(session.on(any())).thenReturn(() -> {});
        AssistantMessageEvent response = new AssistantMessageEvent();
        response.setData(AssistantMessageEvent.AssistantMessageEventData.builder()
                .messageId("message").content("answer").build());
        when(session.sendAndWait(any(MessageOptions.class))).thenReturn(CompletableFuture.completedFuture(response));
        when(factory.buildFor(any(), any())).thenReturn(
                new CopilotChatModel(manager, "auto"));

        BaseAgent built = builder.build(entity);

        Class<? extends BaseAgent> expectedType = "plan_execute".equals(agentType)
                ? StateGraphPlanExecuteAgent.class : StateGraphReActAgent.class;
        assertInstanceOf(expectedType, built);
        assertEquals("copilot", built.runtimeProviderId);
        assertEquals("auto", built.modelName);
        ChatModel graphModel = (ChatModel) ReflectionTestUtils.getField(built, "chatModel");
        graphModel.call(new Prompt("first"));
        graphModel.call(new Prompt("second"));
        verify(manager).createSession(any(CreateSessionOptions.class));
        verify(session, org.mockito.Mockito.never()).close();
    }

    @Test
    void selectedCopilotWithoutRuntimeCredentialDoesNotSilentlySwitchProviders() {
        AgentGraphBuilder builder = mock(AgentGraphBuilder.class, CALLS_REAL_METHODS);
        for (var field : AgentGraphBuilder.class.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) && !field.getType().isPrimitive()) {
                ReflectionTestUtils.setField(builder, field.getName(), mock(field.getType()));
            }
        }
        var mcpWorkspaceAccess = (vip.mate.tool.mcp.runtime.McpWorkspaceAccess)
                ReflectionTestUtils.getField(builder, "mcpWorkspaceAccess");
        when(mcpWorkspaceAccess.scope(any(), org.mockito.ArgumentMatchers.nullable(Long.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        AgentEntity agent = mock(AgentEntity.class);
        when(agent.getId()).thenReturn(1L);
        when(agent.getModelName()).thenReturn("copilot-model");

        var toolRegistry = (ToolRegistry) ReflectionTestUtils.getField(builder, "toolRegistry");
        AgentToolSet toolSet = mock(AgentToolSet.class);
        when(toolRegistry.getEnabledToolSet()).thenReturn(toolSet);
        when(toolSet.withDeniedToolsFiltered(anySet())).thenReturn(toolSet);

        var bindings = (vip.mate.agent.binding.service.AgentBindingService)
                ReflectionTestUtils.getField(builder, "agentBindingService");
        when(bindings.getSkillDiscoveryDeniedTools(1L)).thenReturn(Set.of());
        when(bindings.getEffectiveToolNames(1L)).thenReturn(null);

        var guardConfig = (vip.mate.tool.guard.service.ToolGuardConfigService)
                ReflectionTestUtils.getField(builder, "toolGuardConfigService");
        when(guardConfig.getDeniedTools()).thenReturn(Set.of());

        ModelConfigService modelConfigService =
                (ModelConfigService) ReflectionTestUtils.getField(builder, "modelConfigService");
        ModelConfigEntity copilotModel = mock(ModelConfigEntity.class);
        when(copilotModel.getProvider()).thenReturn("copilot");
        when(copilotModel.getModelName()).thenReturn("copilot-model");
        when(modelConfigService.resolveModel("copilot-model")).thenReturn(copilotModel);

        ModelProviderEntity copilotProvider = mock(ModelProviderEntity.class);
        when(copilotProvider.getProviderId()).thenReturn("copilot");
        when(copilotProvider.getChatModel()).thenReturn("CopilotChatModel");
        ModelProviderService providerService =
                (ModelProviderService) ReflectionTestUtils.getField(builder, "modelProviderService");
        when(providerService.getProviderConfig("copilot")).thenReturn(copilotProvider);
        when(providerService.isProviderConfigured("copilot")).thenReturn(false);
        when(providerService.getProviderUnavailableReason("copilot")).thenReturn("runtime token missing");

        assertThrows(MateClawException.class, () -> builder.build(agent));

        verify(modelConfigService, org.mockito.Mockito.never()).listByType("chat");
    }
}
