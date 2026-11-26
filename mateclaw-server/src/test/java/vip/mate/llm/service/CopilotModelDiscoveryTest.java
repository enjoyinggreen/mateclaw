package vip.mate.llm.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.copilot.generated.rpc.Model;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import vip.mate.exception.MateClawException;
import vip.mate.llm.chatmodel.CopilotRuntimeManager;
import vip.mate.llm.model.DiscoverResult;
import vip.mate.llm.model.ModelProviderEntity;
import vip.mate.llm.oauth.OpenAIOAuthService;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CopilotModelDiscoveryTest {

    @Mock
    private ModelProviderService providerService;

    @Mock
    private ModelConfigService configService;

    @Mock
    private CopilotRuntimeManager copilotRuntimeManager;

    private ModelDiscoveryService service;

    @BeforeEach
    void setUp() {
        ModelProviderEntity provider = new ModelProviderEntity();
        provider.setProviderId("copilot");
        provider.setChatModel("CopilotChatModel");
        provider.setAuthType("sdk-runtime");
        provider.setSupportModelDiscovery(true);
        provider.setSupportConnectionCheck(false);
        when(providerService.getProviderConfig("copilot")).thenReturn(provider);
        service = new ModelDiscoveryService(providerService, configService, new ObjectMapper(),
                org.mockito.Mockito.mock(OpenAIOAuthService.class), copilotRuntimeManager);
    }

    @Test
    @DisplayName("Maps SDK IDs and names without running inference probes")
    void mapsCatalogWithoutProbing() {
        when(providerService.isProviderConfigured("copilot")).thenReturn(true);
        when(configService.listModelsByProvider("copilot")).thenReturn(List.of());
        when(copilotRuntimeManager.listModels()).thenReturn(List.of(
                model("gpt-5.3-codex", "GPT-5.3-Codex"),
                model("claude-sonnet-4.5", "Claude Sonnet 4.5")));

        DiscoverResult result = service.discoverModels("copilot");

        assertEquals(2, result.getTotalDiscovered());
        assertEquals(List.of("gpt-5.3-codex", "claude-sonnet-4.5"),
                result.getDiscoveredModels().stream().map(m -> m.getId()).toList());
        assertEquals(List.of("GPT-5.3-Codex", "Claude Sonnet 4.5"),
                result.getDiscoveredModels().stream().map(m -> m.getName()).toList());
        assertTrue(result.getDiscoveredModels().stream().allMatch(m -> m.getProbeOk() == null));
        assertEquals(2, result.getNewCount());
        verify(copilotRuntimeManager).listModels();
    }

    @Test
    @DisplayName("An empty SDK catalog returns an empty discovery result")
    void emptyCatalogReturnsEmptyResult() {
        when(providerService.isProviderConfigured("copilot")).thenReturn(true);
        when(configService.listModelsByProvider("copilot")).thenReturn(List.of());
        when(copilotRuntimeManager.listModels()).thenReturn(List.of());

        DiscoverResult result = service.discoverModels("copilot");

        assertEquals(0, result.getTotalDiscovered());
        assertTrue(result.getDiscoveredModels().isEmpty());
        assertTrue(result.getNewModels().isEmpty());
    }

    @Test
    @DisplayName("An unavailable Copilot runtime fails discovery explicitly")
    void unavailableRuntimeFailsExplicitly() {
        when(providerService.isProviderConfigured("copilot")).thenReturn(true);
        when(copilotRuntimeManager.listModels()).thenThrow(new IllegalStateException("runtime unavailable"));

        assertThrows(IllegalStateException.class, () -> service.discoverModels("copilot"));
    }

    @Test
    @DisplayName("Discovery refuses a Copilot provider without runtime credentials")
    void missingRuntimeReadinessRejectsDiscovery() {
        when(providerService.isProviderConfigured("copilot")).thenReturn(false);

        assertThrows(MateClawException.class, () -> service.discoverModels("copilot"));
        verifyNoInteractions(copilotRuntimeManager);
    }

    @Test
    @DisplayName("Batch addition accepts only model IDs returned by the Copilot SDK")
    void batchAddRejectsUndiscoveredIds() {
        when(configService.listModelsByProvider("copilot")).thenReturn(List.of());
        when(copilotRuntimeManager.listModels()).thenReturn(List.of(model("gpt-5.3-codex", "GPT-5.3-Codex")));

        int added = service.batchAddModels("copilot", List.of("gpt-5.3-codex", "not-in-catalog"));

        assertEquals(1, added);
        verify(configService).addModelToProvider("copilot", "gpt-5.3-codex", "gpt-5.3-codex", false);
        verify(configService, never()).addModelToProvider("copilot", "not-in-catalog", "not-in-catalog", false);
    }

    @Test
    @DisplayName("Copilot model tests fail rather than sending a generative prompt")
    void testModelDoesNotSendInferencePrompt() {
        var result = service.testModel("copilot", "gpt-5.3-codex");

        assertFalse(result.isSuccess());
        assertNotNull(result.getErrorMessage());
        verifyNoInteractions(copilotRuntimeManager);
    }

    private static Model model(String id, String name) {
        return Model.builder().id(id).name(name)
                .capabilities(com.microsoft.copilot.generated.rpc.ModelCapabilities.builder().build())
                .build();
    }
}
