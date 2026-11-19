# MateClaw Native AgentScope ReAct 执行顺序

以下展示一次需要调用工具、随后得到最终回答的典型流程。实际执行还可能进入总结、审批、超限或继续推理等分支。

```text
AgentScope ReActAgent 启动
│
│  进入 reasoning
▼
MateClaw onReasoning
│
├─ prepareReasoning()
│    ├─ ① ReasoningNode：调用真实模型
│    └─ ② ReasoningDispatcher：决定需要工具
│
└─ next.apply(input)
     │
     ▼
AgentScope 默认 reasoning
│
├─ 调用 MateClaw 的 session.model()
└─ 得到 ToolUseBlock，进入 acting
     │
     ▼
ApplicationGuardedToolkit
│
└─ session.act()
     ├─ ③ guardedBatch / ActionNode：执行工具
     ├─ ④ ObservationNode：处理工具结果
     └─ ⑤ ObservationDispatcher：决定继续
     │
     ▼
工具结果返回 AgentScope
│
│  AgentScope 进入下一轮 reasoning
▼
MateClaw onReasoning
│
├─ ⑥ ReasoningNode：用工具结果调用真实模型
├─ ⑦ ReasoningDispatcher：决定最终回答
└─ FinalAnswerNode + RequestStopEvent
     │
     ▼
AgentScope 结束
```

`Policies` 保存节点和路由器，本身不决定执行顺序；`NativePolicyDriver` 在 AgentScope 的 reasoning 中间件和工具桥回调中显式调用它们。正常工具路径下，AgentScope 完成 acting 后驱动下一轮 reasoning。

源码：

- [NativePolicyDriver](../mateclaw-server/src/main/java/vip/mate/agent/runtime/agentscope/NativePolicyDriver.java)
- [ApplicationGuardedToolkit](../mateclaw-server/src/main/java/vip/mate/agent/runtime/agentscope/ApplicationGuardedToolkit.java)
- [AgentGraphBuilder](../mateclaw-server/src/main/java/vip/mate/agent/AgentGraphBuilder.java)

## Copilot 单轮模型适配方案

记录日期：2026-11-14。参考 Copilot Java SDK `java/v1.0.33`，
提交 `b5bed3faa9346de94af08d7b10096856e1c216e7`。

**状态：候选方案，尚未实现或完成运行验证，不保证与原生单次模型调用完全等价。**

### 目标与边界

MateClaw 保留原有 ReAct 循环；为每次 `ReasoningNode` 模型请求创建 Copilot
单轮适配执行，使用“终止型捕获工具”取回工具调用，真实工具仍由 MateClaw 执行。
同时通过 `CopilotRequestHandler` 拦截 HTTP/WebSocket，记录验证日志。

- 保留 `NativePolicyDriver`、`ReasoningNode`、Dispatcher、Action、
  Observation、最终答案及业务状态管理。
- 新增 Spring AI `ChatModel` 适配器（暂称 `CopilotChatModel`），接入
  `ReasoningNode` 实际调用模型的位置，不替换 AgentScope 的 `session.model()`。
- 每次模型请求建立独立的 Copilot 单轮执行上下文；客户端是否复用与模型状态隔离分开处理。
- Copilot 工具 handler 只捕获请求，不调用真实工具，不复用当前执行真实工具的
  `CopilotToolBridge` handler，避免重复执行。

### 执行顺序

```text
MateClaw ReasoningNode
    │
    ▼
CopilotChatModel.stream(prompt)
    ├─ 适配系统提示词、历史消息、工具定义
    ├─ 注册捕获型工具，设置 isTerminal(true)
    ├─ 订阅 Copilot 消息、错误和完成事件
    └─ 发送本次模型请求
         │
         ▼
Copilot Runtime → 模型
         │
         ├─ 文本回答 → 收集 assistant 消息
         │
         └─ 工具请求
              ├─ 从 assistant.message.toolRequests 收集工具调用
              ├─ 捕获型 handler 不执行真实业务工具
              └─ handler 成功返回，由 terminal 语义结束 Copilot turn
         │
         ▼
适配为 Spring AI ChatResponse
    ├─ 回答文本 → AssistantMessage
    └─ 工具请求 → AssistantMessage.ToolCall
         │
         ▼
MateClaw ReasoningDispatcher
    ├─ 最终回答 → FinalAnswerNode
    └─ 需要工具
         → guardedBatch / ActionNode 执行真实工具
         → ObservationNode
         → ObservationDispatcher
         → 下一轮 ReasoningNode 再次调用 CopilotChatModel
```

### HTTP/WebSocket 验证日志

在 `CopilotClientOptions.setRequestHandler(...)` 注册自定义
`CopilotRequestHandler`。它作为透明观测层，不主动替换模型结果或改变控制流程。

- HTTP：覆盖 `sendRequest(HttpRequest, CopilotRequestContext)`，记录请求、
  响应状态、耗时、流完成、取消与错误；响应体若需检查，应流式旁路采集，
  不提前读完或消耗返回给 Runtime 的 `InputStream`。
- WebSocket：覆盖 `openWebSocket(...)` 并提供记录型转发 handler；
  仅记录握手不足以验证模型交互，还需观测双向消息及连接关闭、取消和错误。
- 使用 MateClaw 运行 ID、模型请求序号及 SDK 可用的关联标识串联日志，
  对照 assistant 事件、捕获型 handler 和真实工具执行记录。
- 日志仅本地、显式开启并限制大小和保留期限；默认只记录脱敏元数据。
  不记录认证头、令牌、Cookie、URL 凭据等秘密；需要检查消息内容时使用
  非敏感测试数据并脱敏，不直接记录生产提示词、工具结果或完整原始报文。

日志用于验证：一次适配执行实际发生多少次模型请求、是否出现额外推理、
是否进入工具回传后的第二次模型调用，以及取消和结束是否正确。
WebSocket 帧数不等于模型请求次数，应结合协议消息和 SDK 事件判断。

### 必须验证的行为

- 单工具：完整取回名称、参数、ID；捕获型 handler 不执行真实工具，
  Copilot 停止后由 MateClaw 执行一次真实工具。
- 多工具：一次模型响应中的全部调用能够完整收集并正确关联；
  不假设第一个 terminal handler 完成时其他调用已全部交付。
- 下一轮上下文：MateClaw 工具调用及结果能正确传回模型；验证历史角色、
  参数和调用 ID 的适配，而不把简单拼接文本当成原生消息等价。
- 无工具：正确返回文本，并适配流式内容、可用 reasoning、usage 和结束信息。
- 失败、权限拒绝、参数错误、超时：terminal 工具仅成功时终止；
  不将失败后的自动恢复误判为单轮完成。
- 隔离：避免跨模型请求残留历史或捕获占位结果；限制可用工具和
  不需要的 Runtime 能力，验证仍可能发生的重试、压缩等额外模型调用。
- 取消与清理：取消传播到 Copilot 执行和传输层，不遗留 session、
  事件订阅或仍运行的请求。

SDK 源码确认了 `toolRequests`、`ToolInvocation`、`isTerminal` 及
`CopilotRequestHandler` 接口存在。`allowMultipleToolCalls(false)` 只是
provider 提示，不能用作强制单工具保证。多工具终止行为、历史适配及
“每次适配恰好一次模型请求”仍需通过运行和上述日志验证。
