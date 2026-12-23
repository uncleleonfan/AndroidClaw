# AndroidClaw SSE 流式解析与 UI 更新链路说明

| 项目 | 内容 |
| --- | --- |
| 文档 | SSE 流式解析、快照节流与 UI 更新链路说明 |
| 文档版本 | v1.0 |
| 日期 | 2026-12-22 |
| 关联文档 | `docs/SESSION_TECH_DESIGN.md` |
| 适用范围 | OpenAI 兼容网关、ConversationRuntime、会话详情 Store/UI |
| 目标 | 说明「日志点 → SSE 解析 → 运行时缓冲/节流 → State → Compose 重组」的完整链路与线程切换 |

---

## 1. 结论摘要

1. **SSE 展示不是前端打字机动画。** 界面显示节奏由模型真实返回的 chunk 和网络到达速度决定；运行时会把多个 `TextDelta` 合并后再发布快照。
2. **解析出一个 `TextDelta` 不会立即刷新界面。** 首个 token 会立即发布一次；后续通常约每 50ms 合并发布一次；大块内容或流程结束会强制发布。
3. **UI 收到的是完整累积文本，不是增量字符。** `RunSnapshot.content` 是运行时 `buffer.toString()`，Reducer 用整段内容覆盖 assistant 消息。
4. **线程切换靠各层协程作用域，而不是在 Reducer 里手动切 Main。**
   - 解析在 `Dispatchers.IO`
   - 运行时缓冲/节流/发布在 `Dispatchers.Default`
   - Store/Reducer/UI State 在 `Dispatchers.Main.immediate`
   - Compose 重组和 Markdown 解析在 Main 线程
5. **日志统一从 `ProviderLog` 输出**，Android Logcat tag 为 `ClawProviders`；对 Authorization、API Key、`sk-`/`ark-`/`key-` token 和 JSON 密钥字段做脱敏，正文按长度截断。

---

## 2. 日志接入

### 2.1 背景

`providers` 是纯 JVM 模块，不能直接使用 `android.util.Log`。因此日志出口采用 `java.util.logging.Logger`：

- Android 上会进入 Logcat；
- JVM 单元测试仍可运行；
- 不引入新依赖。

统一封装位于：

`providers/src/main/kotlin/com/androidclaw/providers/SseStreamParser.kt:26`

```kotlin
internal object ProviderLog {
    private const val TAG = "ClawProviders"
    ...
    fun i(message: String)
    fun w(message: String)
    fun preview(value: String?, maxChars: Int = 2_000): String
}
```

日志级别：

- `INFO`：请求、响应、解析过程、快照/事件摘要
- `WARNING`：HTTP 错误、模型错误、网络错误、解析失败、取消以外的异常

### 2.2 脱敏与截断

`ProviderLog.preview()` 会做以下处理：

1. 连续空白折叠为单个空格；
2. 脱敏 JSON 字段：`api_key`、`apiKey`、`authorization`、`token`、`access_token`；
3. 脱敏 `Bearer xxx`；
4. 脱敏 `sk-`、`ark-`、`key-` 形式的密钥；
5. 默认最多输出 2000 字符，正文预览可进一步限制到 300 字符。

不打印：

- `Authorization` 请求头原值；
- `ModelConfig.apiKey`；
- 完整无截断的响应体。

### 2.3 网关日志点

位置：`providers/src/main/kotlin/com/androidclaw/providers/OpenAiCompatibleGateway.kt`

| 位置 | 内容 |
| --- | --- |
| `streamChat` 请求前 | URL、模型、stream 标记、消息数、max tokens、请求体预览 |
| `streamChat` 响应到达 | HTTP 状态码、Content-Type、request/trace id |
| HTTP 错误 | 状态码与错误体预览 |
| 响应分支判定 | SSE/NDJSON、JSON 非流式兜底、未知类型按 SSE 处理 |
| `Started` 事件 | provider request id、模型 id |
| 非流式 JSON 解析后 | 解析出的事件数 |
| `completeText` | 请求、响应、解析预览、usage、错误 |
| 异常分支 | 取消、网络错误、模型错误、未知异常 |

### 2.4 解析器日志点

位置：`providers/src/main/kotlin/com/androidclaw/providers/SseStreamParser.kt`

| 位置 | 内容 |
| --- | --- |
| `parse()` | SSE 解析开始/结束、是否收到 `[DONE]`、结束原因 |
| `handleLine()` | 每个 `data:` 行、心跳注释、忽略的字段、是否拆分发完整 JSON |
| `dispatchPending()` | 实际送去解析的 payload |
| `handlePayload()` | error 对象、usage、文本片段长度与预览、finish_reason |
| `parseNonStreamCompletion()` | JSON 原始预览、错误对象、内容预览、usage、事件数 |

> 说明：`reasoning_content` / `reasoning` 等推理字段由解析层转换为 `ModelStreamEvent.ReasoningDelta`，与正文分开缓冲、发布快照和展示，并作为 `ContentBlock.Reasoning` 持久化；不进入 `plainText`、不回传给模型，日志只输出截断预览。

### 2.5 查看日志

```bash
adb logcat -s ClawProviders
```

只看警告/错误：

```bash
adb logcat | grep ClawProviders
```

验证命令：

```bash
./gradlew :providers:test --console=plain
```

已验证：测试日志中出现 `ClawProviders` 输出，未出现测试 API Key `sk-test-secret-1234567890`。

---

## 3. SSE 到 UI 的完整链路

```text
SSE data 行
  → SseStreamParser.handlePayload()
  → ModelStreamEvent.TextDelta
  → OpenAiCompatibleGateway.channelFlow.send()
  → ConversationRuntime producer
  → Channel<ModelStreamEvent>(UNLIMITED)
  → Runtime buffer + 节流
  → publish(RunSnapshot(content = buffer.toString()))
  → MutableStateFlow<RunSnapshot?>
  → SessionStore inbox
  → reduceSnapshot()
  → SessionUiState.messages[].plainText
  → Compose 重组
  → MarkdownText(text = message.plainText)
```

### 3.1 解析阶段

`SseStreamParser` 支持：

- 标准多行 `data:` 事件，空行分隔；
- 无空行分隔、每行一个完整 JSON 的非标准输出；
- 心跳注释；
- `[DONE]`；
- HTTP 200 错误对象；
- usage-only chunk；
- `finish_reason` 结束判定；
- 非流式 JSON 兜底解析。

核心代码：

`providers/src/main/kotlin/com/androidclaw/providers/SseStreamParser.kt:171`

```kotlin
if (!content.isNullOrEmpty()) {
    onEvent(ModelStreamEvent.TextDelta(content))
}
```

这里的 `content` 是一个 chunk，可能是一个字、几个字或一句话，**不是固定逐字切分**。

### 3.2 网关发送阶段

`OpenAiCompatibleGateway.streamChat()` 把 parser 事件写入 `channelFlow`：

`providers/src/main/kotlin/com/androidclaw/providers/OpenAiCompatibleGateway.kt:68`

```kotlin
SseStreamParser(json) { event -> send(event) }.parse(body.source())
```

上游整体通过 `flowOn(Dispatchers.IO)` 约束在 IO 线程：

`providers/src/main/kotlin/com/androidclaw/providers/OpenAiCompatibleGateway.kt:153`

### 3.3 运行时消费阶段

`ConversationRuntime` 先启动 producer 把网关流转发到内部 channel：

`agent-core/src/main/kotlin/com/androidclaw/agent/core/engine/ConversationRuntime.kt:270`

```kotlin
val channel = Channel<ModelStreamEvent>(Channel.UNLIMITED)
val producer = launch {
    gateway.streamChat(spec.modelOverride, request).collect { event ->
        channel.send(event)
    }
    channel.close()
}
```

消费循环用 `select` 同时监听事件和超时：

`agent-core/src/main/kotlin/com/androidclaw/agent/core/engine/ConversationRuntime.kt:288`

```kotlin
val outcome = select<ReceiveOutcome> {
    channel.onReceiveCatching { ... }
    onTimeout(limits.flushIntervalMs) { ReceiveOutcome.Timeout }
}
```

---

## 4. 运行时缓冲与节流

### 4.1 关键参数

位置：`agent-core/src/main/kotlin/com/androidclaw/agent/core/engine/ConversationRuntime.kt:50`

```kotlin
data class RuntimeLimits(
    val maxConcurrentRuns: Int = 3,
    val flushIntervalMs: Long = 50,
    val checkpointIntervalMs: Long = 500,
    val checkpointChars: Int = 2048,
)
```

含义：

| 参数 | 默认值 | 作用 |
| --- | --- | --- |
| `flushIntervalMs` | 50ms | UI 快照发布节流间隔，也用于无事件时的超时 flush |
| `checkpointIntervalMs` | 500ms | 数据库 checkpoint 时间阈值 |
| `checkpointChars` | 2048 | 累积字符达到阈值时强制 checkpoint |
| `maxConcurrentRuns` | 3 | 应用级最大并发生成数 |

### 4.2 TextDelta 处理逻辑

位置：`agent-core/src/main/kotlin/com/androidclaw/agent/core/engine/ConversationRuntime.kt:306`

```kotlin
buffer.append(event.text)
dirty = true
```

随后决定是否发布：

```kotlin
val shouldCheckpointHard = isFirst ||
    buffer.length - lastCheckpointLength >= limits.checkpointChars

if (shouldCheckpointHard) {
    flush(forceCheckpoint = true)
} else if (now - lastPublishAt >= limits.flushIntervalMs) {
    flush(forceCheckpoint = false)
}
```

规则：

1. **首个 token 立即 `flush(forceCheckpoint = true)`**；
2. 后续 delta 通常至少间隔约 50ms 才发布一次；
3. 累积文本相对上次 checkpoint 超过 2048 字，会强制 checkpoint 并发布；
4. 如果 50ms 内没有新事件，`select` 的 `Timeout` 分支会 flush 已有内容；
5. 流结束后，如果还有 dirty 内容，会再 flush 一次。

### 4.3 flush 与 publish

位置：`agent-core/src/main/kotlin/com/androidclaw/agent/core/engine/ConversationRuntime.kt:171`

`flush()` 做两件事：

1. 调用 `publish(RunStatus.STREAMING, now)` 发布 UI 快照；
2. 根据 checkpoint 条件把内容写入数据库。

`publish()` 位置：`ConversationRuntime.kt:156`

```kotlin
snapshotFlow.value = RunSnapshot(
    sessionId = spec.sessionId,
    runId = spec.runId,
    assistantMessageId = spec.assistantMessageId,
    seq = seq,
    phase = phase,
    content = buffer.toString(),
    ...
)
```

注意：

- `content` 是**完整累积文本**；
- 推送的是 `RunSnapshot`，不是 `TextDelta`；
- seq 递增，但 `reduceSnapshot` 当前主要按 runId 做过期过滤。

### 4.4 为什么不是每帧刷新

如果每解析一个 chunk 就刷新：

- Compose 会频繁重组；
- `MarkdownText` 会频繁重新 `parseMarkdown(text)`；
- 数据库 checkpoint 可能过于密集。

当前设计把网络事件合并为约 20fps 的 UI 快照，兼顾实时性和渲染成本。

---

## 5. reduceSnapshot 的职责

位置：`feature-session/src/main/kotlin/com/androidclaw/feature/session/SessionReducer.kt:434`

`reduceSnapshot(state, snapshot)` 把一个 `RunSnapshot` 转成新的 `SessionUiState`。它不解析 SSE、不写数据库、不发请求，是纯状态迁移。

### 5.1 处理步骤

1. **空快照忽略**

   ```kotlin
   if (snapshot == null) return ReduceResult(state)
   ```

   运行时结束时可能把 `runState` 清成 `null`；最终状态由 `reduceTerminal` 处理。

2. **过滤过期 run**

   ```kotlin
   if (busy?.runId != null && busy.runId != snapshot.runId) {
       return ReduceResult(state)
   }
   ```

   避免旧 run 的迟到快照串到新回答。

3. **更新生成状态**

   ```kotlin
   val generation = GenerationUi.Busy(
       runId = snapshot.runId,
       assistantMessageId = snapshot.assistantMessageId,
       stopping = busy?.stopping ?: false,
   )
   ```

   驱动停止按钮和“正在生成回答…”提示，并保留此前的 stopping 状态。

4. **把快照内容覆盖到 assistant 消息**

   调用 `applyStreamingSnapshot()`：

   位置：`feature-session/src/main/kotlin/com/androidclaw/feature/session/SessionReducer.kt:585`

   - 消息已存在：
     - `blocks = listOf(MessageBlockUi.Text(snapshot.content))`
     - `plainText = snapshot.content`
     - `status = STREAMING` 或 `PENDING`
     - 清空 notices/error
     - 暂时禁用 retry/regenerate
   - 消息不存在：
     - 新建 assistant 占位消息并追加到列表

5. **保存 activeRunSnapshot 并重算输入区**

   ```kotlin
   state.copy(
       generation = generation,
       messages = messages,
       activeRunSnapshot = snapshot,
   ).recomputeComposer()
   ```

   - `activeRunSnapshot` 用于后续 DB 路径重载时继续叠加流式内容，避免闪烁；
   - `recomputeComposer()` 更新发送按钮可用性和提示文案。

6. **返回 ReduceResult**

   没有附带 command，说明它是纯状态转换；UI 刷新来自 `_state.value` 变化。

---

## 6. 线程切换

### 6.1 调度器总览

| 阶段 | 调度器 | 代码位置 | 说明 |
| --- | --- | --- | --- |
| OkHttp 回调 | OkHttp dispatcher | `awaitResponse()` | 回调里 resume 协程 |
| 请求/应答/SSE 解析 | `Dispatchers.IO` | `OpenAiCompatibleGateway.kt:153` | `flowOn(Dispatchers.IO)` 约束上游 |
| Runtime 消费/缓冲/节流/publish | `Dispatchers.Default` | `AndroidClawApp.kt:48` | 应用级 `applicationScope` |
| 数据库 checkpoint/finalize | Room 执行器 | Repository/DAO | Room suspend 方法内部调度 |
| Store inbox/reducer/State 更新 | `Dispatchers.Main.immediate` | `MainActivity.kt:119` | 页面级 `pageScope()` |
| Compose 重组/Markdown 解析/滚动 | Main | `SessionScreen.kt`、`MarkdownText.kt` | UI 必须在 Main 线程 |

### 6.2 应用级 scope

位置：`app/src/main/kotlin/com/androidclaw/app/AndroidClawApp.kt:48`

```kotlin
val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
```

`ConversationRuntime` 和 `SessionCommandExecutor` 都使用这个 scope。生成任务、节流、DB checkpoint 不依赖页面生命周期。

### 6.3 页面级 scope

位置：`app/src/main/kotlin/com/androidclaw/app/MainActivity.kt:119`

```kotlin
private fun pageScope(): CoroutineScope =
    CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
```

在 `MainActivity.kt:152` 传给 `SessionStore`。

因此 Store 中这些协程都运行在 Main：

- `runtime.runState(sessionId).collect { inbox.send(...) }`
- actor 循环 `for (action in inbox) { reducer.reduce(...); _state.value = ... }`
- 配置、会话 header、 repository observe 等收集器

### 6.4 StateFlow 如何把 Default 发布转到 Main

`StateFlow.collect` 本身不切换调度器；线程由 collector 协程的上下文决定。

Runtime 在 Default 线程写：

```kotlin
snapshotFlow.value = RunSnapshot(...)
```

Store 在 Main.immediate 协程收集：

```kotlin
runtime.runState(sessionId).collect { snapshot ->
    inbox.send(SessionAction.RunSnapshotArrived(snapshot))
}
```

因此新值会调度到 Main 线程执行 collect lambda。

`MutableStateFlow.value` 本身是线程安全的，可跨线程发布和收集。

### 6.5 Compose 更新

`SessionRoute` 在 `feature-session/src/main/kotlin/com/androidclaw/feature/session/ui/SessionScreen.kt:114`：

```kotlin
val state by viewModel.state.collectAsStateWithLifecycle()
```

`_state.value` 在 Main 更新后，触发：

- `SessionScreen`
- `SessionTimeline`
- `MessageItem`
- `AssistantMessage`
- `MarkdownText`

重组。

`MarkdownText.kt:137`：

```kotlin
val blocks = remember(text) { parseMarkdown(text) }
```

文本变化时会重新解析整段 Markdown；这一步在 Main 线程执行，是后续可优化点。

---

## 7. 时序示例

假设模型连续返回 5 个 SSE chunk：

```text
t=0ms   data: {"delta":{"content":"你"}}      → buffer="你"      首 token，立即 publish
t=8ms   data: {"delta":{"content":"好"}}      → buffer="你好"     dirty=true，未满 50ms
t=16ms  data: {"delta":{"content":"，"}}     → buffer="你好，"    dirty=true，未满 50ms
t=45ms  data: {"delta":{"content":"世界"}}   → buffer="你好，世界" 未满 50ms
t=52ms  data: {"delta":{"content":"！"}}      → buffer="你好，世界！" 达到 50ms，publish
```

UI 可能只看到两次文本变化：

1. `你`
2. `你好，世界！`

中间三个 chunk 被合并了，这就是“不是每个 TextDelta 都刷新”的具体表现。

---

## 8. 终止与最终状态

当网关流关闭：

1. Runtime 的 `select` 收到 `Closed`，退出消费循环；
2. 如果 `dirty == true`，再 flush 一次剩余内容；
3. 调用 `finalizeNow()` 写入最终 DB 状态；
4. 清除当前 runState；
5. 发出 `RuntimeEvent.Terminal`；
6. `SessionStore` 收到 Terminal 后执行 `reduceTerminal()`：
   - 消息状态改为 `COMPLETE / STOPPED / FAILED`
   - `generation = Idle`
   - `activeRunSnapshot = null`
   - 触发 `LoadPath` 重新加载数据库快照

因此最终界面状态以数据库为准，流式快照只是过程投影。

---

## 9. 排障建议

### 9.1 日志里有很多 data 行，但界面更新少

正常。说明 SSE chunk 到达频繁，但运行时按约 50ms 合并发布。

### 9.2 首个字出现慢

看日志顺序：

1. `streamChat start`
2. `streamChat response`
3. `SSE parse start`
4. `SSE text delta`
5. `streamChat Started event`
6. `JSON parse` 或 `SSE finish_reason`

如果第 2 步慢，通常是网络/连接；如果第 4 步慢，通常是模型首 token；如果第 4 步有但 UI 仍无内容，检查 `RunSnapshotArrived` 是否到达 Store。

### 9.3 内容一次性出现

可能网关忽略了 `stream=true` 并返回 JSON，网关会走 `JSON (non-stream fallback)` 分支，把完整内容作为一个 `TextDelta` 发出。

### 9.4 密钥泄露检查

日志中不应出现：

- `Bearer sk-...`
- `sk-`、`ark-`、`key-` 后接长随机串
- JSON 中的 `api_key`、`authorization`、`token` 原值

`ProviderLog.preview()` 应统一脱敏。

---

## 10. 已知边界

1. `MarkdownText` 每次文本变化都会重新解析整段 Markdown，且发生在 Main 线程；超长回答可能需要进一步优化。
2. 日志为开发排障用途，SSE 每个 chunk 都会输出一行；生产环境大量会话同时生成时日志量可能偏大。
3. `reduceSnapshot` 当前按 `runId` 过滤过期快照，不按 `seq` 做版本比较；跨 run 由 runId 保护，同 run 内的顺序依赖 `StateFlow` 只保留最新值的语义。
4. 非流式 JSON 兜底会给 UI 一个完整 `TextDelta`，因此不会产生渐进显示效果。
