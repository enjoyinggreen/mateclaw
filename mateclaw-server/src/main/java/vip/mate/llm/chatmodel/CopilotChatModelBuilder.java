package vip.mate.llm.chatmodel;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.stereotype.Component;
import vip.mate.llm.model.ModelConfigEntity;
import vip.mate.llm.model.ModelProtocol;
import vip.mate.llm.model.ModelProviderEntity;

@Component
public class CopilotChatModelBuilder implements ChatModelBuilder {

    private final CopilotRuntimeManager runtimeManager;

    public CopilotChatModelBuilder(CopilotRuntimeManager runtimeManager) {
        this.runtimeManager = runtimeManager;
    }

    @Override
    public ModelProtocol supportedProtocol() {
        return ModelProtocol.COPILOT_NATIVE;
    }

    @Override
    public ChatModel build(ModelConfigEntity model, ModelProviderEntity provider, RetryTemplate retry) {
        return new CopilotChatModel(runtimeManager, model.getModelName());
    }
}
