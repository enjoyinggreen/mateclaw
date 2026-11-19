package vip.mate.llm.embedding;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import vip.mate.llm.dashscope.NativeDashScopeConnectionProperties;
import vip.mate.llm.event.ModelConfigChangedEvent;
import vip.mate.llm.model.ModelConfigEntity;
import vip.mate.llm.model.ModelProviderEntity;
import vip.mate.llm.service.ModelProviderService;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.*;

class EmbeddingModelFactoryInvalidationTest {
    @Test
    void configurationEventsEvictPreviouslyBuiltClientsWithoutInference() {
        ModelProviderService providers = mock(ModelProviderService.class);
        ModelProviderEntity provider = new ModelProviderEntity();
        provider.setProviderId("fixture");
        provider.setChatModel("OpenAIChatModel");
        provider.setBaseUrl("http://127.0.0.1:1/v1");
        provider.setRequireApiKey(false);
        when(providers.getProviderConfig("fixture")).thenReturn(provider);
        when(providers.readProviderGenerateKwargs(provider)).thenReturn(Map.of());
        when(providers.isProviderConfigured("fixture")).thenReturn(true);
        ModelConfigEntity config = new ModelConfigEntity();
        config.setId(9L);
        config.setProvider("fixture");
        config.setModelType("embedding");
        config.setModelName("alias");

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(EmbeddingModelFactory.class,
                    () -> new EmbeddingModelFactory(providers, new NativeDashScopeConnectionProperties()));
            context.refresh();
            EmbeddingModelFactory factory = context.getBean(EmbeddingModelFactory.class);
            var original = factory.build(config);
            assertSame(original, factory.build(config));

            context.publishEvent(new ModelConfigChangedEvent("model-updated"));

            assertNotSame(original, factory.build(config), "An edited configuration must rebuild its client");
        }
    }
}
