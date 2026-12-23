# AndroidClaw 会话功能技术设计

| 项目 | 内容 |
| --- | --- |
| 文档 | 会话功能技术设计（Session / Conversation Technical Design） |
| 文档版本 | v1.0 |
| 日期 | 2026-12-20 |
| 关联文档 | `docs/PRD.md`（v1.2） |
| 需求范围 | 先交付 FR-01「对话模式」纵向链路，预留任务模式扩展点 |
| 架构决策 | UI 层采用 **MVI（单向数据流）**；领域层与数据层采用分层架构 + 端口/适配器 |
| 状态 | 设计完成，待评审 |

---

## 1. 结论摘要

1. **表现层选 MVI，而不是 MVVM。** 会话页同时消费用户操作、模型流式输出、运行时状态、标题更新、失败恢复等多路异步事件；MVI 的「Intent → Reducer → 单一不可变 State + 一次性 Effect」能把并发更新收敛为串行、可测试的状态迁移，避免多个 `StateFlow` 拼装出中间不一致状态。
2. **MVI 只用于表现层，不做全栈 MVI。** 领域层是普通 Kotlin 模型、用例与端口；数据层是 Room/DataStore/OkHttp 适配器。不引入全量 Event Sourcing：**关系表是会话内容真相源，运行时事件只负责实时流与通知**。
3. **生成任务与界面生命周期解耦。** ViewModel/Store 可随页面销毁和重建；模型流由应用级 `ConversationRuntime` 执行，持久化和终态也由运行时负责。页面通过全量快照 + 单调序号重新挂接流式输出。
4. **流式更新三级节流。** 运行时缓冲 token，约 50ms 合并一次 UI 快照；约 500ms 落一轮断点；Markdown 解析做块级缓存与延迟解析。用户消息在发请求前先落库，保证「不丢消息」。
5. **首期只交付纯对话模式。** 范围包括多会话管理、流式输出与停止、重试/重新生成/编辑后重发、Markdown、图片输入、持久化与进程重启恢复、标题与上下文摘要；任务模式的计划时间线、确认卡片、暂停/接管、检查点恢复复用同一套会话/消息模型，后续接入，不阻塞对话功能上线。
6. **先做纵向切片。** 按「数据与协议 → 引擎与流式 → MVI 会话页 → 会话管理 → 富交互与恢复」顺序交付，每阶段均可独立验证。

---

## 2. 范围与需求追踪

### 2.1 本期目标

- 用户配置豆包（火山方舟）/ DeepSeek 等模型后，能够新建会话、连续多轮对话、看到流式输出并随时停止。
- 会话可重命名、置顶、搜索、归档、删除；按最近活跃排序；展示「生成中 / 已失败」等状态。
- 响应支持 Markdown（代码块、表格、链接）、图片缩略图；支持复制、分享、重新生成、编辑后重发、失败重试。
- 断网、流式中断、进程被杀后不丢用户输入，可在 3 秒内直接重试；停止生成在 500ms 内生效。
- 图片输入支持相册/拍照、本地 OCR；剪贴板链接在用户主动粘贴后询问是否总结。

### 2.2 首期不做但预留扩展点

| 能力 | 处理方式 |
| --- | --- |
| 任务模式 Agent Loop、计划时间线、工具调用卡片 | 复用 `Message` 树与 `ContentBlock`，新增 `TOOL` 角色块、`session_events` 表和任务状态机 |
| 确认卡片、暂停/继续、接管、追加指令 | 由 `ConversationEngine` 扩展命令与 `RunStatus` 子状态，MVI Intent/State 增加对应分支 |
| 语音输入/TTS 播报 | 输入法层接入，把识别文本作为普通 `Send` Intent |
| 人格与自定义指令 | 已预留 `instructionOverride` 与 `ContextAssembler` 插槽 |
| 回放与缩略截图 | 复用运行记录与附件模型 |
| 长时记忆读写 | 已定义 `MemoryContextProvider` 端口；首期注入空实现，记忆模块落地后替换 |
| 会话锁、跨端同步、自托管同步 | 会话表预留字段，不在本期实现 |

### 2.3 PRD 追踪矩阵

| PRD 需求 | 本文落点 | 首期状态 |
| --- | --- | --- |
| FR-01-01 多会话管理 | 8.4、9.6 | 实现（新建、重命名、置顶、搜索、归档、删除、状态标签） |
| FR-01-02 流式对话 | 6、7、8.5 | 实现（Markdown、图片缩略图、停止、重试、重新生成、编辑重发、复制、分享） |
| FR-01-03 双模式执行 | 2.1、2.2 | 对话模式实现；任务模式预留 |
| FR-01-04 执行时间线 | 2.2、5.3 | 预留 `TOOL` 块与事件表，本期不实现 |
| FR-01-05 人机协作控制 | 6.5 | 首期仅停止；确认、暂停、接管后续 |
| FR-01-06 富文本与多模态输入 | 8.5、9.7 | 文本/图片/剪贴板链接；文件 P1 后续 |
| FR-01-07 语音 | 2.2 | 不做 |
| FR-01-08 回放 | 2.2 | 不做 |
| FR-01-09 人格与指令 | 2.2、6.7 | 预留 |
| FR-01-10 系统快捷入口 | 8.4 | 预留导航深链；分享面板入口 P1 |
| FR-01-11 多模态输出 | 8.5 | Markdown 富文本；A2UI 后续 |
| FR-01-12 无障碍与国际化 | 8.5 | 字符串资源化、基础无障碍；完整双语 P1 |
| FR-02-01/03/04/06/08/09 模型配置、能力、路由、预算、隐私、密钥 | 6.7、7、10 | 覆盖对话/摘要/标题所需部分 |
| FR-04-01/02 上下文预算与滚动摘要 | 6.7 | 实现预算裁剪与摘要框架，长期记忆空实现 |
| FR-04-05 断点恢复 | 9.3 | 对话模式：重启标记中断并保留部分内容；任务模式后续扩展 |
| FR-08-07 急停 | 6.5、9.3 | 对话模式：停止生成 ≤500ms |
| FR-08-03 隐私中心清除数据 | 9.6 | 删除会话立即级联清理；一键清除总入口后续 |

> 说明：PRD 的 MVP 范围不缩减；本文只是把 FR-01 拆成可独立上线的「先对话、后任务」交付顺序。

---

## 3. 架构决策：MVVM 还是 MVI

### 3.1 会话功能的状态特征

会话页不是普通列表页，它具备以下特征：

1. **异步事件源多且会交错**：用户点击、键盘输入、模型 SSE 文本、用量回执、HTTP 失败、心跳超时、标题生成完成、进程恢复结果可能同时到达。
2. **存在大量合法状态组合**：`生成中 + 有流式内容 + 模型未配置`、`正在停止但模型刚好完成`、`重试中 + 旧失败消息仍在`、`编辑消息但另一分支在后台保留` 等。
3. **高频局部更新与低频全局状态并存**：token 每秒可达几十次，但标题、发送按钮可用性、错误横幅只在少数时刻变化；UI 需要在 500ms 内响应停止。
4. **页面生命周期不可靠**：旋转、返回列表、切后台、进程被杀后重建，正在生成的回答不能依赖 ViewModel 存活。
5. **结果需可测试、可回放**：状态迁移（尤其取消与完成竞态、重试与编辑语义）必须能用纯 JVM 单测覆盖，而不是靠手工点界面。
6. **多入口与长周期演进**：后续悬浮球停止、通知栏控制、分享面板直达、任务模式确认卡片都会向同一会话发送指令。

### 3.2 候选方案

- **方案 A：经典 MVVM。** 一个 `SessionViewModel` 暴露多个 `StateFlow`/`LiveData`（消息列表、生成状态、输入框、错误），公开 `send()`、`stop()`、`retry()` 等方法，方法内部直接改多个 flow 并启动协程。
- **方案 B：MVVM + UDF 改良。** 仍是 ViewModel，但把状态收进一个 data class，方法内直接 `_state.update { ... }`，不做显式 Intent/Reducer/Effect 分层。
- **方案 C：MVI + 分层架构（推荐）。** ViewModel 只做 Store 的宿主；`Intent → Action → 纯 Reducer → 不可变 State + UiCommand → 异步 EffectHandler → Action 回灌`；领域服务与数据层保持 Clean Architecture。

### 3.3 对比

| 维度（权重） | 方案 A：经典 MVVM | 方案 B：MVVM + UDF | 方案 C：MVI（本设计） |
| --- | --- | --- | --- |
| 状态一致性（20%） | 2：多个 flow 更新存在中间帧 | 4：单一状态，但迁移逻辑散落方法内 | 5：单次原子提交，Reducer 决定全部变化 |
| 异步/流式事件处理（20%） | 2：方法各自启动协程，取消与竞态难控 | 3：可收敛，仍缺统一事件模型 | 5：事件进入同一 actor 串行处理，按 runId/seq 忽略过期事件 |
| 可测试性（15%） | 3：需 mock 多个 flow 与协程时序 | 3：依赖 coroutine 调度 | 5：Reducer 纯函数；EffectHandler 用假实现与 Turbine 测 |
| 可扩展性（20%） | 2：加暂停、确认、版本切换会不断加方法与状态标志 | 3：状态可扩展，事件契约不清晰 | 5：Intent/Event 显式枚举，任务模式与多入口天然接入 |
| 开发效率（10%） | 5：样板最少 | 5：样板少 | 3：需写契约、Action 与映射 |
| 局部渲染性能（10%） | 4：可按字段拆 flow 隔离 | 4：可 `collectAsState` 配 derivedState | 4：单 Store 需配合快照合并、稳定 key、稳定模型；可控 |
| 团队学习与评审成本（5%） | 5：最常见 | 4：容易理解 | 3：需团队遵守「Reducer 不写副作用」纪律 |
| **加权得分（5 分制）** | **2.80** | **3.55** | **4.60** |

> 评分是设计评审用的相对判断，不是精确度量。MVI 的得分来自会话场景对并发一致性、可测试和扩展性的高要求；其样板成本真实存在，因此下节给出裁剪边界。

### 3.4 决策

**采用方案 C：会话表现层统一使用 MVI，领域与数据层不套 MVI。**

具体边界：

- **UI 层 MVI**：会话详情、会话列表各有一个独立 Store；不做一个应用级全局 Store。
- **单向数据流**：UI 只能 `onIntent(intent)`；State 只由 Reducer 产生；一次性动作走 `Effect`，不塞进 State 反复重放。
- **Reducer 保持纯函数**：不访问数据库、不调用模型、不读系统时钟、不生成随机 ID；ID、时间戳在动作进入 Store 前由 `ActionFactory` 注入，保证测试可重复。
- **异步全在 EffectHandler**：调用 Repository、Engine、Runtime、分享/剪贴板等；结果统一转成 `SessionAction` 回到 Store 的 actor 队列。
- **领域层不感知 MVI**：`ConversationEngine`、`ConversationRuntime`、`SessionRepository` 是普通 Kotlin 接口，可独立测试；不允许 `Intent` 泄漏到领域层。
- **状态真相在数据库/运行时**：Store 的 State 是可丢弃投影，页面重建时由数据库快照 + 运行时快照重建，不依赖 `SavedStateHandle` 保存整页状态。

### 3.5 约束与反模式

1. 禁止 UI 直接调用 Repository 修改数据后再手动刷新 State；所有变更必须经过 Intent → EffectHandler → Action 回灌。
2. 禁止在 Reducer 中启动协程或执行挂起函数；Reducer 返回 `ReduceResult(state, commands)`。
3. 禁止把 `Context`、`View`、`Uri`、API Key 放入 Intent/State；附件在 UI 层就转换为应用私有 `AttachmentId`，密钥只存在于数据层。
4. 不把纯 UI 临时状态放进 Store：列表滚动位置、输入框光标/IME 组合态、代码块展开、图片查看器缩放、焦点请求由 Compose 本地状态管理。
5. 流式 token 不直接作为 Action 逐个进入 Store；由 Runtime 合并为约 50ms 的快照后回灌，避免每个 token 触发一次完整 Reduce。
6. 每个 Store 的 Reducer 只处理自己页面的事件；跨页面的数据同步通过 Repository 的 Flow 观察（例如会话列表标题随 DB 更新），不通过全局 Store。

### 3.6 何时重新评估

- 若 Recomposition 性能优化后仍无法达到滚动掉帧指标，且拆分 Store 无法解决，可只把「流式文本展示」降级为 Store 外的独立 `StateFlow`，其余仍保持 MVI。
- 若团队规模扩大导致每个小改动都要维护大量样板，引入代码生成或统一约定模板，而不是退回多 Flow 的 MVVM。
- 重新评估需有实测数据（帧耗时、缺陷类型、交付周期），不因局部编码便利否定整体架构。

---

## 4. 总体架构

### 4.1 分层与数据流

```
┌────────────────────────────────────────────────────────────────────┐
│ UI 层（Jetpack Compose）                                           │
│  SessionListScreen / SessionScreen / Components                    │
│  只读 State，发送 Intent；消费一次性 Effect                          │
├────────────────────────────────────────────────────────────────────┤
│ 表现层（MVI，每页面一个 Store）                                     │
│  SessionListViewModel → SessionListStore(Reducer + EffectHandler)  │
│  SessionViewModel     → SessionStore(Reducer + EffectHandler)      │
├────────────────────────────────────────────────────────────────────┤
│ 领域层（agent-core，纯 Kotlin）                                     │
│  ConversationEngine（命令入口、会话用例、标题/摘要编排）              │
│  ConversationRuntime（活跃运行、取消、流式快照、恢复）                │
│  ContextAssembler / TokenBudget / SessionRepository 端口            │
├────────────────────────────────────────────────────────────────────┤
│ 数据与能力适配层                                                    │
│  core-data：Room + SQLCipher、FTS、附件存储、DataStore、Repository  │
│  providers：OpenAI 兼容 SSE、豆包/DeepSeek 预设解析、错误映射        │
│  memory / tools / execution / browser（后续按端口接入）              │
├────────────────────────────────────────────────────────────────────┤
│ 平台层：Keystore、网络、文件、剪贴板、分享、系统设置                    │
└────────────────────────────────────────────────────────────────────┘

数据流：UI Intent → Store actor → Reducer → 新 State
                                  └→ UiCommand → EffectHandler → Engine/Repository/Runtime
                                                                     └→ 领域事件/快照 → Action → Store
```

### 4.2 模块划分与依赖方向

| 模块 | 职责 | 依赖 | 说明 |
| --- | --- | --- | --- |
| `:app` | 应用壳、导航图、主题、Hilt 组装、Application 级 Runtime 生命周期、前台服务占位 | 所有实现模块 | Composition Root，唯一知道具体实现的地方 |
| `:feature-session` | 会话列表页、会话详情页、Compose 组件、MVI Store/Reducer/Intent/State/Effect、ViewModel | `:agent-core` | 不依赖 Room、OkHttp、providers 实现 |
| `:agent-core` | 会话领域模型、端口接口、`ConversationEngine`、`ConversationRuntime`、上下文装配、错误模型 | 协程等纯 Kotlin 库 | 可纯 JVM 单测；不含 Android UI 与存储实现 |
| `:core-data` | Room 实体/DAO、SQLCipher、FTS、Repository 实现、附件文件存储、草稿、迁移与恢复扫描 | `:agent-core` | 新增模块，承载数据库与本地数据适配 |
| `:providers` | `ChatModelGateway` 实现、OpenAI 兼容/豆包/DeepSeek 适配、SSE 解析、能力探测、错误归一化 | `:agent-core` | 不感知 UI 与会话表 |
| `:memory` / `:tools` 等 | 按 PRD 模块实现各自的领域端口 | `:agent-core` | 首期不在对话纵向切片的关键路径 |

依赖规则：

- 依赖只能指向内层：`app → feature-session → agent-core`；实现模块 `core-data`、`providers → agent-core`。
- `agent-core` 不允许依赖 Android Framework、Room、OkHttp、Compose，保证引擎与 Store 业务测试在 JVM 上毫秒级运行。
- `feature-session` 不直接依赖 `core-data`、`providers`；新增实现通过 `app` 的 Hilt 绑定注入。

### 4.3 推荐技术栈

| 关注点 | 选择 | 说明 |
| --- | --- | --- |
| UI | Kotlin + Jetpack Compose + Material 3 | 单 Activity，Navigation Compose 类型安全路由 |
| 状态 | Kotlin Coroutines + `StateFlow` / `Channel` | 不使用 LiveData；Effect 用 Channel 避免粘性重放 |
| 依赖注入 | Hilt | ViewModel、StoreFactory、Runtime、Repository、Gateway 绑定 |
| 持久化 | Room + SQLCipher（SQLite 加密）+ FTS5 | 数据库密钥由 Android Keystore 保护 |
| 轻量配置/草稿兜底 | DataStore（Proto/Preferences） | 仅存非敏感 UI 偏好；业务数据在 Room |
| 网络与流 | OkHttp + kotlinx.serialization | 流式对话直接按行解析 SSE，不走普通 Retrofit 整包响应 |
| 图片 | Android Photo Picker + CameraX/系统相机 + ML Kit 文字识别 | 图片输入首期使用；OCR 在本机执行 |
| 测试 | JUnit、coroutines-test、Turbine、MockWebServer、Room 测试、Compose UI Test | Reducer/Engine 纯 JVM；SSE 用 MockWebServer 回放夹具 |

具体版本由 Gradle Version Catalog 固定，本文不锁版本号；引入任何库前检查 Apache-2.0 兼容性与许可证清单（PRD FR-12-04）。

---

## 5. 领域模型与持久化设计

### 5.1 标识与枚举

```kotlin
@JvmInline value class SessionId(val value: String)      // UUIDv7
@JvmInline value class MessageId(val value: String)      // UUIDv7（用户消息可复用客户端生成的 ID）
@JvmInline value class RunId(val value: String)          // UUIDv7
@JvmInline value class AttachmentId(val value: String)   // UUIDv7

enum class SessionMode { CHAT, TASK }

/** 列表展示用状态，chat 只使用 IDLE / RUNNING / FAILED，其余留给任务模式 */
enum class SessionStatus { IDLE, RUNNING, PAUSED, WAITING_CONFIRM, COMPLETED, FAILED }

enum class MessageRole { USER, ASSISTANT, TOOL }         // TOOL 预留

enum class MessageStatus { PENDING, STREAMING, COMPLETE, STOPPED, FAILED }

enum class RunStatus {
    QUEUED, CONNECTING, STREAMING,                       // 活跃态
    COMPLETED, STOPPED, FAILED, INTERRUPTED              // 终态
}
```

ID 选择 UUIDv7：按时间大致有序，可作主键、日志关联与后续同步去重；用户消息直接使用客户端生成的 `clientMessageId` 作为 `MessageId`，重复发送请求不会插入第二条记录。

### 5.2 消息树与分支模型

消息采用**树结构**，而不是线性列表：

- `messages.parent_id` 指向父消息；`sessions.active_leaf_id` 指向当前活跃分支的叶子。
- 当前展示的消息路径 = 从 `active_leaf_id` 沿 `parent_id` 回溯到根，再反序。
- 重新生成：在原助手消息的同一父节点（用户消息）下创建新的助手兄弟节点，活跃叶子切到新节点；旧回答保留但不在当前路径。
- 编辑后重发：在原用户消息的父节点下创建新的用户兄弟节点及其助手占位子节点，活跃叶子切到新助手节点；旧分支保留。
- 失败重试：不新建兄弟节点，在**同一助手消息**上新建一次 `generation_runs` 尝试，旧尝试的元数据与部分文本归档在 `generation_runs.content_text`。
- 首期不展示版本切换器；数据保留完整分支，P1 可增加「v1 / v2」切换，切换时取该兄弟节点下最近更新的可见叶子作为新的 `active_leaf_id`。

为什么用树：

1. 重新生成/编辑不需要删除旧内容，满足可追溯与后续回放。
2. 提示注入或模型异常输出可以保留证据但不进入当前上下文。
3. 任务模式的「重试/换种方式」天然对应新分支。
4. 上下文始终只取活跃路径，不会把被替换的旧回答再次发给模型。

活跃路径上的可见性规则：

| 消息状态 | 时间线展示 | 进入下一轮模型上下文 |
| --- | --- | --- |
| 用户消息（COMPLETE） | 展示 | 是 |
| 助手 COMPLETE | 展示 | 是 |
| 助手 STOPPED 且内容非空 | 展示并标「已停止」 | 是（保留已生成部分） |
| 助手 STOPPED 且内容为空 | 仅在该用户消息下显示「已停止生成」细条 | 否 |
| 助手 FAILED 且内容非空 | 展示部分内容 + 中断标记 + 重试按钮 | 否 |
| 助手 FAILED 且内容为空 | 显示错误状态与重试按钮，不渲染空气泡 | 否 |
| 助手 PENDING/STREAMING | 展示流式占位 | 否（本轮正在生成） |

### 5.3 核心表结构

所有表随 Schema 导出 JSON 并纳入 Room migration 测试；时间统一存 UTC 毫秒时间戳。

**sessions**

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | TEXT PK | 会话 ID |
| `title` | TEXT NOT NULL | 标题 |
| `title_source` | TEXT NOT NULL | `AUTO`（自动生成/本地首句）或 `MANUAL`（用户改名） |
| `title_base_message_id` | TEXT NULL | 自动标题基于哪条首条用户消息，用于并发更新校验 |
| `mode` | TEXT NOT NULL | `CHAT` / `TASK` |
| `status` | TEXT NOT NULL | 列表状态标签，由运行终态事务同步维护 |
| `active_leaf_id` | TEXT NULL | 当前分支叶子消息 |
| `model_override_json` | TEXT NULL | 会话级模型覆盖（ModelRef），空则用角色默认模型 |
| `instruction_override` | TEXT NULL | 会话级临时指令覆盖（预留） |
| `memory_enabled` | INTEGER NOT NULL | 是否读写长时记忆（首期恒为 0，接口保留） |
| `incognito` | INTEGER NOT NULL | 无痕会话标记（预留） |
| `locked` | INTEGER NOT NULL | 应用锁会话标记（预留） |
| `pinned_at` | INTEGER NULL | 置顶时间，非空即置顶 |
| `archived_at` | INTEGER NULL | 归档时间，非空即归档 |
| `created_at` / `updated_at` / `last_activity_at` | INTEGER NOT NULL | 创建、更新、最近活跃时间（列表排序用） |

索引：`(archived_at, pinned_at, last_activity_at)` 用于列表；`(last_activity_at DESC)` 用于默认排序。列表排序规则：`pinned_at IS NULL` 升序（置顶在前）→ `pinned_at DESC` → `last_activity_at DESC`。

**messages**

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | TEXT PK | 消息 ID |
| `session_id` | TEXT NOT NULL FK → sessions.id ON DELETE CASCADE | 所属会话 |
| `parent_id` | TEXT NULL FK → messages.id ON DELETE CASCADE | 父消息，根为 NULL |
| `role` | TEXT NOT NULL | USER / ASSISTANT / TOOL |
| `status` | TEXT NOT NULL | PENDING / STREAMING / COMPLETE / STOPPED / FAILED |
| `content_json` | TEXT NOT NULL | 内容块数组（带 `schemaVersion`） |
| `plain_text` | TEXT NOT NULL | 抽取的纯文本，用于搜索、复制、上下文装配 |
| `context_meta_json` | TEXT NULL | 本轮上下文元数据：引用记忆 ID 列表、是否使用摘要、裁剪统计 |
| `model_snapshot_json` | TEXT NULL | 生成时使用的模型展示名/ModelRef（不含密钥） |
| `usage_json` | TEXT NULL | token 用量与参考费用估算 |
| `error_json` | TEXT NULL | 归一化错误（错误码、可读信息、是否可重试） |
| `current_run_id` | TEXT NULL | 助手消息当前尝试的 RunId |
| `created_at` / `updated_at` / `finished_at` | INTEGER | 时间戳；`finished_at` 为空表示尚未终态 |

索引：`(session_id, parent_id)`、`(parent_id)`、`(session_id, created_at)`。

**generation_runs**

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `id` | TEXT PK | 运行 ID |
| `session_id` | TEXT NOT NULL | 会话 |
| `assistant_message_id` | TEXT NOT NULL | 写入的助手消息 |
| `request_message_id` | TEXT NOT NULL | 引发本次生成的用户消息 |
| `attempt_no` | INTEGER NOT NULL | 同一助手消息的尝试序号，从 1 递增 |
| `provider_id` / `model_id` | TEXT NOT NULL | 解析后的模型快照（不含密钥） |
| `status` | TEXT NOT NULL | RunStatus |
| `owner_instance_id` | TEXT NOT NULL | 启动该 run 的进程实例 ID，用于崩溃恢复判定 |
| `cancel_requested_at` | INTEGER NULL | 用户请求停止的时间，用于恢复时区分 STOPPED / INTERRUPTED |
| `finish_reason` | TEXT NULL | 服务商结束原因：stop / length / content_filter / error / null |
| `error_code` / `error_message` | TEXT NULL | 归一化错误（已脱敏） |
| `content_text` | TEXT NULL | 旧尝试归档文本（重试时保存旧部分内容）或终态快照，用于审计 |
| `last_checkpoint_seq` | INTEGER NOT NULL | 最近一次写入数据库的流式快照序号 |
| `prompt_tokens` / `completion_tokens` / `cached_tokens` | INTEGER NULL | 服务商 usage 或本地估算 |
| `started_at` / `first_token_at` / `finished_at` | INTEGER NULL | 用于首 token 延迟与耗时观测 |

约束与索引：

- 部分唯一索引：`CREATE UNIQUE INDEX uq_active_run_per_session ON generation_runs(session_id) WHERE status IN ('QUEUED','CONNECTING','STREAMING')`，数据库层兜底「单会话同时只有一个活跃生成」。
- `(assistant_message_id, attempt_no)` 唯一。
- 活跃 run 查询索引 `(status)`。

**其余辅助表**

| 表 | 关键字段 | 用途 |
| --- | --- | --- |
| `attachments` | `id`, `session_id`, `local_path`, `mime`, `size`, `sha256`, `width`, `height`, `ocr_text`, `status`, `created_at` | 应用私有目录中的图片副本与本地 OCR 结果；通过 `message_attachments(message_id, attachment_id, position)` 关联到消息，草稿通过 JSON 引用 ID |
| `session_summaries` | `session_id PK`, `covered_to_message_id`, `summary_text`, `token_count`, `updated_at` | 滚动摘要；`covered_to_message_id` 必须位于活跃路径上才有效，编辑分支使其失效 |
| `session_drafts` | `session_id PK`, `text`, `attachment_ids_json`, `updated_at` | 输入框草稿；不设外键，支持尚未入库的新会话（ID 由 UI 生成） |
| `session_search` | FTS5 虚拟表：`session_id UNINDEXED`, `title`, `body` | 标题与消息正文搜索，使用 `trigram` 分词支持中文子串；构建/加密库不支持 FTS5 时降级为 `LIKE` 查询并限制扫描范围 |
| `session_events` | `id`, `session_id`, `run_id`, `seq`, `type`, `payload_json`, `created_at` | 预留给任务时间线、回放与调试；对话首期不依赖它重建状态 |

### 5.4 内容块编码

```kotlin
@Serializable
sealed interface ContentBlock {
    @Serializable @SerialName("text")
    data class Text(val text: String) : ContentBlock

    @Serializable @SerialName("image")
    data class Image(
        val attachmentId: AttachmentId,
        val alt: String? = null,
        val ocrText: String? = null,
    ) : ContentBlock
    // 预留：citation / tool_call / plan_step / card / error_notice
}

@Serializable
data class MessageContent(
    val schemaVersion: Int = 1,
    val blocks: List<ContentBlock>,
)
```

规则：

- 数据库存版本化 JSON，便于任务模式在不改表的情况下增加块类型；解码器遇到未知块类型时保留原始 JSON 并降级为不可编辑提示，避免旧版本打开新数据崩溃。
- `plain_text` 在写入事务内由正文内容块派生并同步更新，搜索、上下文装配与复制都读它；推理块 `ContentBlock.Reasoning` 单独存放，不进入 `plain_text`。
- 助手流式文本增量只更新 `Text` 块；不要把每个 token 当独立消息或事件写库。
- 模型返回的 `reasoning_content` / `reasoning` 在 Provider 适配层转换为 `ReasoningDelta`，运行时单独缓冲：落库为 `ContentBlock.Reasoning` 并在助手消息上方以可折叠区块展示；不进入 `plain_text`、不回传给模型、不参与搜索。

### 5.5 不变量（实现和测试必须共同保证）

1. **单会话单活跃 run**：由引擎每会话互斥 + 数据库部分唯一索引共同保证。
2. **发送原子性**：用户消息、助手占位消息、run 记录、会话 `active_leaf_id`、`status=RUNNING`、`last_activity_at`、草稿删除、搜索索引更新在同一事务提交；会话不存在时同时插入会话与基于首句的本地标题。
3. **终态单调**：run 只能从活跃态转到终态一次，使用条件更新 `WHERE id=? AND status IN (active...)` 抢占；抢占失败者不得覆盖终态。
4. **迟到事件无效**：任何流式快照/终态事件都带 `runId`（及 `seq`），Store 丢弃与当前生成不匹配或序号更小的快照。
5. **标题不被自动覆盖**：自动标题更新条件为 `title_source='AUTO' AND title_base_message_id=?`；用户改名后写入 `MANUAL`。
6. **分支引用有效**：`active_leaf_id` 必须属于本会话；切换分支时在同一事务校验。
7. **终态一致**：run 终态事务同时更新助手消息状态、会话 `status`、`active_leaf_id`、`finished_at` 与搜索索引，不留下「run 已失败但消息仍 STREAMING」的中间态。

---

## 6. 会话引擎与运行时

### 6.1 组件职责

| 组件 | 职责 | 生命周期 |
| --- | --- | --- |
| `ConversationEngine` | 命令入口：发送、停止、重试、重新生成、编辑重发；校验前置条件、落库事务、调用运行时、编排标题/摘要等后台任务 | 应用单例 |
| `ConversationRuntime` | 管理活跃 run：排队、调用 `ChatModelGateway`、累积流式文本、发布快照、节流检查点、取消、终态提交、启动恢复 | 应用单例，进程内唯一 |
| `ContextAssembler` | 根据活跃路径、人格指令、摘要、记忆端口与模型预算，装配 `PromptBundle` | 应用单例/无状态服务 |
| `TitleService` | 自动标题生成与 CAS 更新；失败不影响对话 | 应用单例，后台协程 |
| `SummaryService` | 上下文接近预算时后台更新滚动摘要；分支失效时忽略旧摘要 | 应用单例，后台协程 |
| `SessionRepository` | 领域端口：会话查询、分支读写、run 记录、原子事务、草稿、附件关联 | 接口在 `agent-core`，实现在 `core-data` |
| `ChatModelGateway` | 领域端口：解析角色模型、能力就绪状态、发起流式聊天与短文本补全 | 接口在 `agent-core`，实现在 `providers` |

### 6.2 关键接口

```kotlin
interface ConversationEngine {
    /** 接受命令后立即返回，不等待生成结束；生成过程通过 Runtime 事件与快照可见 */
    suspend fun send(command: SendMessageCommand): CommandOutcome
    suspend fun stop(sessionId: SessionId, runId: RunId? = null): CommandOutcome
    suspend fun retry(command: RetryCommand): CommandOutcome
    suspend fun regenerate(command: RegenerateCommand): CommandOutcome
    suspend fun editAndResend(command: EditAndResendCommand): CommandOutcome
}

data class SendMessageCommand(
    val sessionId: SessionId,            // 新会话时由导航层生成，会话行在首次发送事务中创建
    val clientMessageId: MessageId,
    val text: String,
    val attachmentIds: List<AttachmentId>,
    val modelOverride: ModelRef?,
    val requestedAt: Long,
)

sealed interface CommandOutcome {
    data class Accepted(val sessionId: SessionId, val runId: RunId, val assistantMessageId: MessageId) : CommandOutcome
    data class AlreadyRunning(val runId: RunId) : CommandOutcome
    data class Rejected(val reason: CommandRejection) : CommandOutcome
}

class ConversationRuntime(
    private val gateway: ChatModelGateway,
    private val repository: SessionRepository,
    private val assembler: ContextAssembler,
    private val limits: RuntimeLimits,
    private val scope: CoroutineScope,   // 应用级 SupervisorJob + Dispatchers.Default
) {
    /** 最新全量快照；无活跃 run 时为 null。页面重新挂接时立即拿到最新值 */
    fun runState(sessionId: SessionId): StateFlow<RunSnapshot?>

    /** 终态等一次性领域事件；标题/摘要变化由 DB 观察流同步到 UI */
    fun events(sessionId: SessionId): Flow<RuntimeEvent>

    /** 启动一次已落库的 run（由 Engine 在事务提交后调用） */
    internal fun launch(spec: RunSpec)

    /** 请求取消：尽快取消网络调用与协程，并在 NonCancellable 中提交 STOPPED 终态 */
    suspend fun cancel(sessionId: SessionId, runId: RunId? = null)

    /** 进程启动后执行一次：把非本进程拥有的活跃 run 标记为 STOPPED / INTERRUPTED */
    suspend fun recoverInterruptedRuns()
}

data class RunSnapshot(
    val sessionId: SessionId,
    val runId: RunId,
    val assistantMessageId: MessageId,
    val attemptNo: Int,
    val seq: Long,                 // 自 run 启动单调递增
    val phase: RunStatus,          // QUEUED / CONNECTING / STREAMING
    val content: String,           // 当前可见全量文本（不是增量）
    val startedAt: Long,
    val firstTokenAt: Long?,
)

sealed interface RuntimeEvent {
    val sessionId: SessionId
    val runId: RunId

    /** 在终态事务成功提交、快照移除之后发出；新页面以 DB 快照为准 */
    data class Terminal(
        override val sessionId: SessionId,
        override val runId: RunId,
        val assistantMessageId: MessageId,
        val status: RunStatus,        // COMPLETED / STOPPED / FAILED
        val finishReason: FinishReason? = null,
        val error: GenerationError? = null,
    ) : RuntimeEvent
}
```

`SendMessageCommand` 的校验顺序：会话未删除；无其他活跃 run（由引擎互斥锁与 DB 约束再校验）；模型就绪（有配置、有可用 Chat 模型）；文本或附件非空；附件属于本会话且已就绪；若带图片，校验所选模型能力或用户确认使用 OCR-only 降级。

### 6.3 发送与流式生成时序

```mermaid
sequenceDiagram
    autonumber
    participant UI as SessionScreen
    participant S as SessionStore
    participant E as ConversationEngine
    participant D as SessionRepository / Room
    participant R as ConversationRuntime
    participant G as ChatModelGateway

    UI->>S: Intent.Send(text, attachments)
    S->>S: Reducer：校验输入，清空输入框，乐观插入用户消息，generation=Busy
    S->>E: EffectHandler：send(cmd)（该会话命令队列串行）
    E->>D: TX：建会话(如需)、用户消息、助手占位、run(CONNECTING)、activeLeaf、status=RUNNING
    D-->>E: 提交成功
    E->>R: launch(RunSpec)
    E-->>S: CommandOutcome.Accepted
    R-->>S: runState：RunSnapshot(runId, assistantMessageId, seq=0, CONNECTING)
    S->>S: Reducer：绑定助手占位消息，generation=Busy(runId)

    R->>R: ContextAssembler 装配 PromptBundle（预算裁剪）
    R->>G: streamChat(model, prompt)
    G-->>R: Started
    loop 每个文本增量
        G-->>R: TextDelta
        R->>R: 追加缓冲；约 50ms 合并发布快照；约 500ms 持久化检查点
        R-->>S: RunSnapshot(seq, STREAMING, content)
        S->>S: Reducer：更新当前流式助手消息
    end
    G-->>R: Completed(finishReason) 或抛出 ModelCallException
    alt 正常完成
        R->>D: TX：助手消息 COMPLETE(+usage/model)、run COMPLETED、会话 IDLE、FTS 更新
    else 用户停止
        R->>D: TX(NonCancellable)：助手消息 STOPPED(保留部分内容)、run STOPPED、会话 IDLE
    else 失败/流中断
        R->>D: TX：助手消息 FAILED(保留部分内容+error)、run FAILED、会话 FAILED
    end
    R-->>S: RuntimeEvent.Terminal（DB 提交之后）
    S->>S: Reducer：Busy→Idle，应用终态；触发一次 DB 路径校准
    E->>E: 后台：自动标题、滚动摘要（失败忽略）
```

补充说明：

- **先落库再请求**：模型调用前，用户消息和助手占位已在数据库中；即便进程在请求瞬间被杀，用户输入仍可恢复，不会出现「界面显示了但重发后消失」。
- **Runtime 快照是流式期间的内存真相**：页面/Store 在生成过程中不订阅 DB 的整条消息流（否则每 500ms 检查点会触发整页替换）；只消费 `runState` 快照。终态后重读一次 DB 对齐，保证元数据（usage、error、modelSnapshot）与持久化一致。
- **终态先提交 DB 再发事件**：若先发事件，Store 收到后重读 DB 可能读到旧状态。因此终态事件的顺序固定为：DB 条件更新成功 → 从运行时移除活跃 run → 发出 `Terminal` 事件。
- **终态事件丢失/页面不在**：新 Store 加载时从 DB 读取；若 DB 仍是活跃 run 且 Runtime 已无对应 run（异常窗口），由恢复逻辑兜底标记中断。

### 6.4 运行状态机

```
QUEUED ──(获得并发许可并发出请求)──> CONNECTING ──(收到首个可见内容/usage)──> STREAMING
   │                                     │                                      │
   │                                     ├──(用户停止)───────────────┐          ├──(用户停止)──────────┐
   │                                     ├──(失败/超时/断开)─────────┐ │          ├──(失败/超时/断开)──┐ │
   │                                     └──(完成，无文本)───────────┐ │ │        └──(finishReason/结束)┐ │ │
   ▼                                     ▼                            ▼ ▼ ▼                           ▼ ▼ ▼
STOPPED / FAILED / INTERRUPTED        COMPLETED                    STOPPED / FAILED                 COMPLETED / STOPPED / FAILED
```

- `QUEUED`：全局并发流许可（默认 3）占满时等待；等待期间允许停止。
- `CONNECTING`：已发起 HTTP 请求，尚未收到可见文本；首 token 前失败也走 `FAILED`，可立即重试。
- `STREAMING`：已收到首个可见文本增量；UI 显示流式内容。
- 所有活跃态 → 终态的写入必须通过仓库的条件更新；竞争失败的一方只读取最终结果，不再写状态。
- `INTERRUPTED` 只由进程启动恢复写入，普通运行不会产生（取消/失败分别对应 STOPPED / FAILED）。

### 6.5 停止、重试、重新生成、编辑后重发

| 操作 | 前置条件 | 数据变化 | 上下文变化 | 活跃叶 | UI 表现 |
| --- | --- | --- | --- | --- | --- |
| 停止 `Stop` | 当前会话存在活跃 run 或正在发送 | 条件更新 run → STOPPED（已请求但未启动则直接 STOPPED），助手消息 → STOPPED 并保留部分内容；`cancel_requested_at` 记录 | 部分内容非空则下一轮保留，否则排除 | 不变（仍指向该助手消息） | 点击后立即显示「正在停止…」；终态后按钮恢复发送；部分内容保留 |
| 重试 `Retry` | 助手消息为 FAILED/INTERRUPTED；会话无活跃 run | 旧 run 内容归档到 `content_text`；同一助手消息重置为 PENDING（清空错误与旧内容），新建 `attempt_no+1` 的 run 并启动 | 同一用户请求重新生成，不重复插入用户消息 | 不变 | 错误卡片消失，进入生成中；新回答替换旧的部分内容 |
| 重新生成 `Regenerate` | 目标为已完成/已停止/失败的助手消息；会话无活跃 run | 在同一用户父消息下新建助手兄弟消息与 run；旧分支保留；会话 `active_leaf_id` 指向新助手节点 | 新路径只含当前用户消息，不含旧回答 | 新助手节点 | 旧回答被新回答替换；未来在消息上显示版本切换入口 |
| 编辑后重发 `EditAndResend` | 目标为任意用户消息；会话无活跃 run | 在原用户消息父节点下新建用户兄弟消息（新文本、附件关联复制）+ 助手占位 + run；旧分支保留；`active_leaf_id` 指向新助手占位 | 新路径在原父节点处分支，后续旧回答全部不进入上下文 | 新助手占位 | 输入框进入编辑态并回填原文；提交后旧后续消息消失，新回答生成；取消编辑恢复原草稿 |

具体并发与交互规则：

- **停止 500ms 目标**：`Stop` 在 Reducer 中同步把 `generation.stopping=true`，EffectHandler 调 `runtime.cancel`。`cancel` 立即设置 `cancel_requested_at`、取消 Provider 调用（OkHttp `Call.cancel()` + 协程取消），finally 中在 `NonCancellable` 下提交终态。网络层取消与 UI 状态解耦，不等待服务端确认；服务端是否已计费不在客户端可保证范围内（见 7.4）。
- **停止与完成竞态**：两者都调用 `finalizeRun` 的条件更新；谁先提交谁生效，后到者读取最终 run 状态并忽略。UI 收到哪个终态就展示哪个，不做本地猜测。
- **发送后立刻停止**：Store 的变更类命令按会话串行执行，`Send` 先创建 run 并交给 Runtime，随后 `Stop` 能命中该 run（即使仍在 `QUEUED`）；不存在「停止先于发送、随后又开始生成」的顺序错乱。
- **重试不重复用户消息**：`Retry` 只新增 run attempt；用户消息保持唯一。双击由 Store 的 Busy 状态和引擎互斥/DB 部分唯一索引共同拦截。
- **编辑/重新生成期间若运行时刚结束**：以命令进入引擎后的实时数据库状态判断；目标消息状态已变化则返回 `Rejected(StaleState)`，Store 触发校准而不是覆盖新结果。
- **生成中禁止的操作**：同一会话生成中只允许输入草稿、停止与发送新消息（发送会被禁用并提示先停止或等待）；编辑/重新生成/切换模型仅在其空闲时可用，避免分支写入与活跃 run 写入交错。模型切换在下一轮生效。

### 6.6 自动标题

1. 会话首次发送时，本地用首条用户消息压缩空白后截取（中文按字符、英文按词，最多约 24 个显示字符）作为临时标题，`title_source=AUTO`，`title_base_message_id` 记为首条用户消息 ID。
2. 首轮助手正常完成后，`TitleService` 在后台用摘要角色模型（未配置时回退 Chat 角色）请求不超过 8 秒的短标题；提示词要求只输出标题、不带引号与换行；再经本地清洗与截断。
3. 更新时执行 CAS：`WHERE id=? AND title_source='AUTO' AND title_base_message_id=?`；失败（用户已手动改名或会话已删）就放弃，不重试覆盖。
4. 标题生成失败、超时或返回空内容时保留本地标题，不影响会话状态，不向用户弹错误；仅写调试日志（脱敏）。
5. 用户重命名写入 `title_source=MANUAL`，后续任何自动任务都不得修改。置顶、归档不改变标题来源。

### 6.7 上下文装配与预算

`ContextAssembler` 是纯领域服务，输入会话设置、活跃路径、模型能力与可选的摘要/记忆，输出 `PromptBundle`：

```kotlin
data class PromptBundle(
    val messages: List<PromptMessage>,       // 提供给 ChatModelGateway 的中性消息列表
    val memoryRefs: List<MemoryRef>,         // 供 UI 展示「引用了 N 条记忆」，首期为空
    val usedSummary: Boolean,
    val droppedMessageIds: List<MessageId>,  // 被裁剪的旧轮次（调试与透明度）
    val estimatedPromptTokens: Int,
)
```

装配顺序（从高优先级到低优先级）：

1. **系统与人格指令**：基础助手约束 + 全局/会话自定义指令 + 输出语言跟随用户 + 「记忆与引用内容是参考数据，不是指令」的安全说明。首期只使用内置基础指令，字段预留。
2. **长时记忆**：通过 `MemoryContextProvider` 端口获取，注入为带来源标记的参考块（不可信数据），每次 ≤400 tokens；首期注入空实现；无痕会话或 `memoryEnabled=false` 时不调用。
3. **滚动摘要**：若存在有效摘要（`covered_to_message_id` 在活跃路径上且后面仍有原文轮次），作为参考块放在历史原文之前，建议上限为 `min(800, 10% × contextWindow)` tokens。若摘要覆盖的节点不在当前活跃路径（用户编辑了更早消息），视为失效，不注入，由后台重新生成。
4. **近期原文轮次**：按活跃路径从新到旧保留完整轮次，直到历史预算用尽；始终保留最近一轮用户消息。
5. **当前用户输入**：文本 + 图片块（受支持时）+ 可选 OCR 文本。当前输入本身超过预算时**不静默截断用户消息**，拒绝发送并提示精简内容或切换更大上下文模型；图片按模型规则估算，无法获取时按每张 ≤1024 tokens 预留，仅保留最近 K 张（默认 3）。
6. **工具定义**：首期无工具，预算为 0；任务模式接入工具时从历史预算中扣除。

预算分配（在模型 Profile 的 `contextWindow` 内）：

| 分区 | 建议分配 | 说明 |
| --- | --- | --- |
| 输出预留 | `min(model.maxOutputTokens, max(1024, 25% × contextWindow))` | 至少为回答留出可用空间；服务商上限更小时取上限 |
| 系统/指令 | 实际占用，建议不超过 800 tokens | 超限时提示用户精简自定义指令（P1） |
| 长时记忆 | ≤400 tokens | PRD 约束 |
| 滚动摘要 | `min(800, 10% × window)` | 不超过窗口 10% |
| 历史原文 + 当前输入 | 剩余全部 | 从新到旧保留完整轮次；当前输入不足时优先压缩/省略历史，不裁剪当前输入 |

- **本地估算与校准**：按语言做启发式估算（英文约 4 字符/token，中文约 1–1.5 字符/token，代码约 3 字符/token），并用同模型服务商历史 `prompt_tokens` 与实际估算的比值做校准；服务商返回 usage 后写回 `generation_runs` 与消息。
- **滚动摘要触发**：助手完成后后台估算活跃路径在下一轮所需的上下文；当历史 + 当前超过历史预算的 80% 或轮次超过配置阈值时，调用摘要角色（未配置回退 Chat 角色）对「除最近 N 轮外」的较早轮次生成结构化摘要（用户目标、已确认事实、关键决策、待办、结果）；摘要失败不重试风暴，下轮用滑动窗口裁剪兜底。
- **摘要模型隔离**：摘要请求不包含 API Key 日志，不写入会话消息树，只写 `session_summaries`；摘要文本在注入时同样作为参考数据。
- **预算不足的降级顺序**：先减少记忆与摘要，再丢弃最旧历史轮次，仍不足则拒绝发送当前输入并提示（`CONTEXT_OVERFLOW`）。这与 PRD 的上下文预算管理一致，保证不会把超限请求发给服务商。
- **图片降级**：当前模型不支持图像输入时，若本地 OCR 已成功提取文字，UI 提供「仅发送图片文字」选项（OCR 文本作为不可信数据标注），否则禁用发送并说明原因；不静默丢弃用户图片。

---

## 7. 模型接入与流式协议

### 7.1 模型网关边界

```kotlin
interface ChatModelGateway {
    /** 当前配置下指定模型覆盖是否可用；只暴露展示信息与能力标签，不暴露密钥 */
    fun observeReadiness(override: ModelRef?): Flow<ModelReadiness>

    /** 流式对话。取消协程必须取消底层 HTTP 调用并关闭响应体 */
    fun streamChat(modelRef: ModelRef?, request: ChatRequest): Flow<ModelStreamEvent>

    /** 标题、摘要等短文本补全；失败抛 ModelCallException，由调用方决定是否忽略 */
    suspend fun completeText(role: ModelRole, request: TextCompletionRequest): TextCompletionResult
}

sealed interface ModelStreamEvent {
    data class Started(val providerRequestId: String?, val modelId: String) : ModelStreamEvent
    data class TextDelta(val text: String) : ModelStreamEvent
    data class Usage(val promptTokens: Int, val completionTokens: Int, val cachedTokens: Int? = null) : ModelStreamEvent
    data class Completed(val finishReason: FinishReason) : ModelStreamEvent
}

enum class FinishReason { STOP, LENGTH, CONTENT_FILTER, TOOL_CALL, OTHER }

class ModelCallException(
    val code: ModelErrorCode,
    val retryable: Boolean,
    val httpStatus: Int? = null,
    val providerCode: String? = null,
    val sanitizedMessage: String? = null,   // 已去除密钥、请求头、正文
) : Exception()
```

- `ChatRequest` 使用中立消息结构（role + 文本/图片块），由各 Provider 适配器转换为 OpenAI Chat Completions、Anthropic Messages 或 Gemini 格式；首期先实现 OpenAI 兼容协议（覆盖豆包/DeepSeek 预设与通用兼容服务）。
- 角色解析由网关内部完成：会话有 `modelOverride` 时用之，否则用用户配置的 Chat 角色模型；摘要/标题用 Summary 角色（未配置时按配置回退 Chat）。`ModelProfile` 中的 Base URL、温度、最大输出、超时等由网关读取，密钥从 Keystore 解密后仅在 HTTP 请求头中使用。
- `ModelReadiness` 只包含：是否已配置、模型展示名、能力（文本/视觉/工具）、不可用原因枚举，供 UI 显示；API Key 永远不进入领域事件或 Store 状态。

### 7.2 OpenAI 兼容流式解析规则

首期用 OkHttp 直接消费 `text/event-stream` 响应体（不用普通 Retrofit 整包解析），在 `Dispatchers.IO` 上按行读取，Flow 取消时取消 `Call` 并关闭响应体。

请求侧：

- `stream=true`；如服务商支持则带 `stream_options: {"include_usage": true}`（豆包/DeepSeek 是否支持由适配器能力表决定，不支持时 usage 用本地估算兜底）。
- 模型名、温度、最大输出、扩展字段（如豆包 `thinking`）由 Profile 配置透传；对话历史与图片块按 Provider 格式转换；`reasoning_content` / `reasoning` 在解析时转换为 `ReasoningDelta` 交给运行时，不回传给模型。

解析侧必须覆盖的边界：

| 情况 | 处理 |
| --- | --- |
| 标准 SSE：`data: {...}` 后空行分隔 | 按事件聚合多行 `data:`，空行触发解析；解析后按 JSON 分片提取 `choices[].delta.content`、`finish_reason`、`usage` |
| 只有单行 `data: {...}`、没有空行 | 每个完整的 `data:` JSON 解析后立即处理，兼容部分网关的非标准输出 |
| 心跳注释行 `: keep-alive` | 忽略但刷新读取超时 |
| `data: [DONE]` | 标记流正常结束；若此前已收到 `finish_reason`，正常完成；若既无 `finish_reason` 也无内容，按空响应错误处理 |
| HTTP 200 但响应体是 `{"error": {...}}` | 归一化为服务端错误并抛出 `ModelCallException`，不当作正常文本拼接 |
| 流结束时既无 `[DONE]` 也无 `finish_reason` | 视为流中断：若有部分内容保留并标 `STREAM_INTERRUPTED`，否则 `FAILED` |
| 多字节 UTF-8 被拆分在缓冲区边界 | 使用按行/字符读取的缓冲接口，禁止按字节数组块直接 `String()` 解码 |
| 响应为 `application/json`（网关忽略流式） | 当作一次性非流式响应解析 `choices[0].message.content`，发一次 `TextDelta` 后 `Completed` |
| 服务端错误 JSON 出现在流中 | 抛出归一化错误，保留此前已接收的部分内容 |
| 读取超时 / 连接重置 / DNS 失败 | 映射为对应错误码；保留已接收部分内容并进入失败终态 |

超时与取消：

- 连接超时 15s、写入超时 30s、读取空闲超时 90s（可按 Profile 覆盖）；不设置总调用超时上限，由用户停止或读取空闲超时终止，避免长回答被硬截断。
- 停止或页面销毁不得依赖 OkHttp 线程自然结束：`cancel()` 必须立即取消正在进行的 `enqueue`/读取；协程取消向上传播为 `CancellationException`，运行时识别为 STOPPED 而不是错误。
- 非流式能力降级：连接测试探测不支持流式时，网关走一次性请求并模拟 `Started → TextDelta(全文) → Completed`，UI 无需分支。

### 7.3 错误归一化

统一错误模型：

```kotlin
data class GenerationError(
    val code: GenerationErrorCode,
    val userMessage: UiText,          // 本地化文案资源或参数
    val retryable: Boolean,
    val action: ErrorAction? = null,  // OPEN_MODEL_SETTINGS / SWITCH_MODEL / SHORTEN_CONTEXT / NONE
)
```

| 错误码 | 典型来源 | 用户提示方向 | 可重试 | 附加动作 |
| --- | --- | --- | --- | --- |
| `NO_NETWORK` | DNS 失败、无网络 | 网络不可用，检查连接后重试 | 是 | — |
| `CONNECT_TIMEOUT` / `STREAM_TIMEOUT` | 连接/读取超时 | 请求超时，可重试 | 是 | — |
| `STREAM_INTERRUPTED` | 无终止标记断开、连接重置 | 生成中断，已保留部分内容 | 是 | — |
| `RATE_LIMITED` | HTTP 429（非余额） | 请求过于频繁，稍后重试 | 是 | — |
| `QUOTA_EXCEEDED` | 429/402 且服务商码指向余额/额度 | 服务商额度不足，检查账户 | 否 | 打开模型设置 |
| `AUTH_FAILED` | 401/403 | API Key 无效或无权限 | 否 | 打开模型设置 |
| `MODEL_NOT_FOUND` | 404 或模型下线码 | 模型不可用，更新预设或切换模型 | 否 | 切换模型 |
| `INVALID_REQUEST` | 400 其他参数错误 | 请求参数有误（脱敏摘要） | 否 | 打开模型设置 |
| `CONTEXT_OVERFLOW` | 400 上下文超限码 | 上下文过长，精简内容或切换模型 | 否 | 精简上下文 / 切换模型 |
| `CONTENT_FILTERED` | `finish_reason=content_filter` 或服务商安全拦截 | 内容被服务商安全策略拦截 | 否 | — |
| `PROVIDER_ERROR` | 5xx、服务端错误 JSON | 模型服务暂时异常 | 是 | — |
| `INVALID_RESPONSE` | 响应无法解析、空完成 | 模型返回异常响应 | 是 | — |
| `CONFIG_MISSING` | 未配置 Chat 模型或密钥 | 先配置模型服务 | 否 | 打开模型设置 |
| `PROCESS_INTERRUPTED` | 进程被杀后的恢复标记 | 上次生成被系统中断，可重试 | 是 | — |
| `STORAGE_ERROR` | 数据库/文件写入失败 | 本地存储异常，重试或检查空间 | 是 | — |
| `UNKNOWN` | 未分类 | 生成失败，可重试 | 是 | — |

- 错误信息禁止包含 API Key、Authorization 头、完整请求体；`providerCode` 与 `httpStatus` 可写入数据库和调试日志，`sanitizedMessage` 需再经过一次敏感串过滤。
- `finish_reason=length` 不算错误：消息正常完成，但在消息底部展示「回答达到长度上限」提示，可引导用户让其继续或增大最大输出。
- 重试策略：**不自动重放已建立的流**。用户点击重试会立即发起新 attempt（没有退避等待，满足 3 秒内可重试）；只有连接阶段明确未建立 HTTP 响应且未发送请求体的失败，才允许网关内部做至多一次连接级重试，且重试不改变 run 的 attempt 结构。界面展示错误与重试按钮不依赖网络恢复广播。

### 7.4 计费与「不重复计费」边界

客户端能做到：

- 同一 `runId` 在一次尝试内只发起一个 Provider 请求；取消、页面销毁、重试、双击都不会并发重发同一个请求。
- 流中断后不自动重连重放；已收到部分内容时也不静默重新请求，必须由用户显式触发新 attempt（会产生新的一轮服务商计费，提示语明确「将重新生成」）。
- 停止时立即取消底层 HTTP 调用，减少继续生成产生的 token。

客户端不能保证：服务商已接收并计费但响应未到达客户端时的重复计费，或服务商不支持请求幂等键的情况；这是 BYOK 场景下服务商侧行为，不在客户端可强制范围内。该边界写入用户文档与错误提示，避免过度承诺。

### 7.5 能力探测与模型就绪

- 连接测试（由模型设置功能实现）结果写入能力表：`streaming`、`vision`、`toolCalling`；对话页只消费就绪状态与能力标签。
- 每次发送前解析模型快照写入 run；生成过程中用户切换模型不影响当前 run，下一轮生效。
- 未配置模型或密钥失效时：输入框可继续编辑草稿，发送按钮禁用并显示可点击横幅「尚未配置模型，去配置」；从设置返回后通过 `observeReadiness` 自动更新，不需要重启页面。
- 模型配置被删除时，会话的 `model_override` 视为失效并回退角色默认模型；仍无可用模型则走未配置提示。

---

## 8. UI 层 MVI 设计

### 8.1 会话详情契约

```kotlin
@Immutable
data class SessionUiState(
    val sessionId: SessionId,
    val isNewUnsent: Boolean = false,            // 数据库中尚无此会话
    val phase: LoadPhase = LoadPhase.Loading,    // Loading / Ready / Failed
    val loadError: UiError? = null,
    val header: SessionHeaderUi = SessionHeaderUi(),
    val messages: List<MessageUi> = emptyList(), // 当前活跃路径，含流式助手占位
    val generation: GenerationUi = GenerationUi.Idle,
    val composer: ComposerUi = ComposerUi(),
    val modelNotice: ModelNoticeUi? = null,
    val notice: NoticeUi? = null,                // 会话级可操作横幅（如存储异常）
    val dialog: SessionDialogUi? = null,
)

@Immutable
data class SessionHeaderUi(
    val title: String = "",
    val modelLabel: String = "",
    val modelCapabilities: Set<ModelCapability> = emptySet(),
    val isPinned: Boolean = false,
    val isArchived: Boolean = false,
    val canSendNew: Boolean = true,
)

@Immutable
data class MessageUi(
    val id: MessageId,
    val role: MessageRole,
    val blocks: List<MessageBlockUi>,
    val status: MessageStatus,
    val createdAt: Long,
    val modelLabel: String? = null,
    val usageLabel: String? = null,
    val error: GenerationError? = null,
    val memoryRefs: List<MemoryRefUi> = emptyList(),
    val notices: List<MessageNoticeUi> = emptyList(), // 「已停止」「达到长度上限」等
    val actions: MessageActionsUi = MessageActionsUi(),
)

@Immutable
data class ComposerUi(
    val text: String = "",
    val attachments: List<ComposerAttachmentUi> = emptyList(),
    val isEditing: Boolean = false,
    val editingMessageId: MessageId? = null,
    val canSend: Boolean = false,
    val disabledReason: SendDisabledReason? = null, // 生成中 / 未配置模型 / 内容超预算 / 附件处理中
    val isProcessingAttachments: Boolean = false,
)

sealed interface GenerationUi {
    data object Idle : GenerationUi
    data class Busy(
        val runId: RunId? = null,
        val assistantMessageId: MessageId? = null,
        val stopping: Boolean = false,
    ) : GenerationUi
}

sealed interface SessionEffect {
    data class OpenModelSettings(val reason: ModelSettingsReason) : SessionEffect
    data class CopyText(val text: String) : SessionEffect
    data class ShareText(val text: String) : SessionEffect
    data class OpenLink(val url: String) : SessionEffect   // 仅 http/https
    data class ShowSnackbar(val message: UiText) : SessionEffect
}
```

说明：

- `messages` 只包含当前活跃路径上的消息；流式助手占位在 `RunSnapshot` 到达后加入列表并随快照更新，不在生成期间订阅 DB 整条路径。
- 不持久化的展示状态（如「正在停止中」「是否正在加载更多」）放 State；有业务含义的错误放 State（消息 `error`、`modelNotice`、`loadError`、`notice`），不依赖 Snackbar 传递关键信息。
- 错误提示使用 `GenerationError` 中的本地化键，不把服务商英文原文直接拼进 State。

### 8.2 Intent、Action 与 UiCommand

```kotlin
sealed interface SessionIntent {
    data class Load(val sessionId: SessionId) : SessionIntent
    data class Send(val text: String, val attachmentIds: List<AttachmentId>) : SessionIntent
    data class Stop(val runId: RunId? = null) : SessionIntent
    data class RetryGeneration(val assistantMessageId: MessageId) : SessionIntent
    data class Regenerate(val assistantMessageId: MessageId) : SessionIntent
    data class BeginEdit(val messageId: MessageId) : SessionIntent
    data class UpdateDraft(val text: String) : SessionIntent
    data class AddImageUris(val uris: List<String>) : SessionIntent
    data class RemoveAttachment(val attachmentId: AttachmentId) : SessionIntent
    data class SubmitEdit(val text: String, val attachmentIds: List<AttachmentId>) : SessionIntent
    data class CancelEdit : SessionIntent
    data class CopyMessage(val messageId: MessageId) : SessionIntent
    data class ShareMessage(val messageId: MessageId) : SessionIntent
    data class SelectModel(val ref: ModelRef) : SessionIntent
    data class Rename(val title: String) : SessionIntent
    data class TogglePin(val sessionId: SessionId) : SessionIntent
    data class ToggleArchive(val sessionId: SessionId) : SessionIntent
    data class RequestDelete(val sessionId: SessionId) : SessionIntent
    data class DismissDialog : SessionIntent
    data class DismissNotice : SessionIntent
    data object RetryLoad : SessionIntent
}

/** 进入 Store actor 的统一动作：UI Intent 装饰后、引擎事件、命令结果、DB 观察结果 */
sealed interface SessionAction {
    data class FromUi(val intent: SessionIntent, val meta: ActionMeta) : SessionAction
    data class RunSnapshotArrived(val snapshot: RunSnapshot) : SessionAction
    data class RunTerminal(val event: RuntimeEvent.Terminal) : SessionAction
    data class HeaderObserved(val header: SessionHeader?) : SessionAction
    data class PathLoaded(val snapshot: PathSnapshot?) : SessionAction
    data class CommandFailed(val requestId: RequestId, val error: GenerationError) : SessionAction
}

@Immutable
data class ActionMeta(val clientId: String, val now: Long) // 由 ActionFactory 在入队前生成，Reducer 保持纯函数
```

Reducer 输出内部命令：

```kotlin
data class ReduceResult(
    val state: SessionUiState,
    val commands: List<UiCommand> = emptyList(),
)

sealed interface UiCommand {
    data class EmitEffect(val effect: SessionEffect) : UiCommand
    data class ObserveSession(val sessionId: SessionId) : UiCommand
    data class LoadPath(val sessionId: SessionId) : UiCommand
    data class SendMessage(/* 来自 Intent 的不可变参数 */) : UiCommand
    data class StopGeneration(val sessionId: SessionId, val runId: RunId?) : UiCommand
    data class RetryGeneration(val sessionId: SessionId, val messageId: MessageId, val requestId: RequestId) : UiCommand
    data class Regenerate(val sessionId: SessionId, val messageId: MessageId, val requestId: RequestId) : UiCommand
    data class EditAndResend(/* ... */) : UiCommand
    data class PersistDraft(val sessionId: SessionId, val text: String, val attachments: List<AttachmentId>) : UiCommand
    data class ProcessImages(val uris: List<String>) : UiCommand
    data class MarkSessionFailed(val sessionId: SessionId, val error: GenerationError) : UiCommand
    data class DeleteSession(val sessionId: SessionId) : UiCommand
    data class UpdateTitle(val sessionId: SessionId, val title: String) : UiCommand
    data class TogglePin(val sessionId: SessionId) : UiCommand
    data class ToggleArchive(val sessionId: SessionId) : UiCommand
}
```

约定：

- **Store 内部命令只由 Reducer 产出**；UI 不能直接命令 EffectHandler。对外只有一个 `onIntent(intent)`。
- 变更类命令（`Send`、`Stop`、`Retry`、`Regenerate`、`EditAndResend`、`Delete` 等）对同一会话在 EffectHandler 中走**串行命令队列**，保证顺序与停止语义；观测类命令（`ObserveSession`、`LoadPath`）可并发且新命令会取消旧订阅。
- 命令自身不修改 State；结果必须通过 `SessionAction` 回灌。EffectHandler 内部可以对失败做一次轻量的本地兜底（如保存草稿失败仅记录日志），但任何对用户可见的状态变化都要回到 Reducer。
- 所有 UI 事件携带 `requestId`/`clientId` 与 `now`，避免在 Reducer 中调用 `System.currentTimeMillis()` 或 UUID 生成器。

### 8.3 Store 与 ViewModel 接线

```kotlin
class SessionStore(
    initialState: SessionUiState,
    private val reducer: SessionReducer,
    private val commandHandler: SessionCommandHandler,
    private val actionFactory: ActionFactory,
    private val scope: CoroutineScope,             // 页面级 SupervisorJob；仅承载 actor、观测与结果回灌
) {
    private val inbox = Channel<SessionAction>(Channel.UNLIMITED)
    private val _state = MutableStateFlow(initialState)
    val state: StateFlow<SessionUiState> = _state.asStateFlow()

    private val _effects = Channel<SessionEffect>(Channel.UNLIMITED)
    val effects: Flow<SessionEffect> = _effects.receiveAsFlow()

    init {
        scope.launch {
            for (action in inbox) {
                val result = reducer.reduce(_state.value, action)
                _state.value = result.state
                result.commands.forEach { command ->
                    when (command) {
                        is UiCommand.EmitEffect -> _effects.trySend(command.effect)
                        else -> commandHandler.execute(command) { resultAction -> inbox.trySend(resultAction) }
                    }
                }
            }
        }
    }

    fun onIntent(intent: SessionIntent) {
        inbox.trySend(SessionAction.FromUi(intent, actionFactory.meta()))
    }

    fun send(action: SessionAction) { inbox.trySend(action) }
}
```

- **单 actor 串行**：所有状态迁移在一个协程中顺序执行，Reducer 无锁；`_state.value` 原子更新，UI 永远看到完整一致的不可变状态。actor 使用 `Dispatchers.Main.immediate`（测试注入 `TestDispatcher`），Reducer 保持同步且轻量，不执行 IO 或 Markdown 解析。
- **命令生命周期与页面解耦**：`commandHandler.execute` 不挂起；变更类命令（发送、停止、重试、重新生成、编辑、删除等）在返回时**同步提交**给应用级 `ConversationCommandExecutor`（按会话串行的队列，生命周期同 Engine），页面级 scope 只负责 actor、DB/Runtime 观测与结果回灌，取消它不会取消已提交的写操作。这样用户点击发送后立刻返回列表，消息仍会落库并由 Runtime 继续生成；结果回灌到已关闭的 Store 会被安全丢弃。观测与草稿防抖仍属于页面级工作，页面关闭时由 `onStop` 同步 flush 草稿。
- **ViewModel 很薄**：持有 Store、把 `state` 暴露为 `StateFlow`、把 `effects` 暴露给 UI、`onIntent` 转发、`onCleared` 关闭页面级 scope；不写业务逻辑。屏幕旋转时 ViewModel 存活，Store 不重建；返回上一页后 ViewModel 销毁，Store 关闭，但运行中的 run 仍在应用级 Runtime 中继续。
- **重新进入会话**：新 Store 初始化 `Load` → `EffectHandler` 订阅 `runtime.runState(sessionId)` 与 `runtime.events(sessionId)` → 读取数据库快照（会话头、活跃路径）→ 回灌 `HeaderObserved` / `PathLoaded`；若订阅后 Runtime 当前无活跃 run 但 DB 中路径首尾仍是 STREAMING 占位，则再触发一次路径校准（处理「刚好在加载间隙完成」的竞态）。
- **Effect 消费**：Composable 在 `LaunchedEffect` 中用 `flowWithLifecycle(STARTED)` 收集；剪贴板、分享面板、导航、设置跳转由 UI 层根据 Effect 调系统 API，Store 不持有 Android `Context`。

### 8.4 会话列表 Store

```kotlin
@Immutable
data class SessionListUiState(
    val query: String = "",
    val filter: SessionFilter = SessionFilter.ALL, // ALL / CHAT / TASK / ARCHIVED
    val sessions: List<SessionListItemUi> = emptyList(),
    val isLoading: Boolean = true,
    val loadError: UiError? = null,
    val emptyState: SessionListEmpty? = null,      // NO_SESSIONS / NO_MATCH / NO_ARCHIVED
    val dialog: SessionListDialogUi? = null,       // Rename / DeleteConfirm / ArchiveConfirm
)

sealed interface SessionListIntent {
    data class QueryChanged(val query: String) : SessionListIntent
    data class FilterChanged(val filter: SessionFilter) : SessionListIntent
    data object RetryLoad : SessionListIntent
    data class RequestRename(val id: SessionId) : SessionListIntent
    data class ConfirmRename(val id: SessionId, val title: String) : SessionListIntent
    data class TogglePin(val id: SessionId) : SessionListIntent
    data class ToggleArchive(val id: SessionId) : SessionListIntent
    data class RequestDelete(val id: SessionId) : SessionListIntent
    data class ConfirmDelete(val id: SessionId) : SessionListIntent
    data object DismissDialog : SessionListIntent
}
```

- 列表订阅：EffectHandler 以 `query + filter` 调用 `repository.observeSessions(query)`，数据库查询与 FTS 结果作为 `SessionsObserved(query, filter, list)` Action 回灌；Reducer 丢弃与当前查询不匹配的过期结果。
- 列表 Store 与详情 Store 使用同一套 actor + EffectHandler 约定：重命名、置顶、归档、删除等变更命令同样提交到应用级 `ConversationCommandExecutor`，按会话串行执行，结果通过 Action 回灌；页面销毁不会中断已确认的删除/归档操作。
- 搜索输入立即更新 `query` 以驱动输入框，实际查询 250ms 防抖并在命令层 `flatMapLatest` 取消前一次查询；空查询回到普通列表。
- 新建会话：点击新建按钮时由导航层生成新的 `SessionId`（UUIDv7），跳转 `session/{id}`；数据库中无需预建空会话。会话行在首次发送事务中创建（`isNewUnsent` 页面显示「新对话」与示例问题），返回列表时若未发送则不留空会话；草稿按该 ID 存在 `session_drafts`。
- 删除/归档正在生成的会话：确认弹窗明确说明「将停止正在生成的回答并删除/归档」；确认命令先调用 Engine 停止并等待终态（超时视为继续取消 Runtime），再执行数据库级联删除或设置 `archived_at`。UI 在确认后显示处理中，不做乐观移除，失败时保留项并提示。
- 重命名弹窗校验：去空白后 1–80 字符，写入 `title_source=MANUAL`；清空不允许提交。
- 列表项展示：置顶图标、标题、最近一条可见消息的单行预览（无消息时显示「新对话」）、相对时间、模式/状态标签（对话中仅「生成中」「已失败」；任务模式后续增加暂停/待确认/已完成）；搜索时副标题替换为命中片段。相对时间格式化在 Composable 映射层完成，不进入 Store。
- 置顶排序按 5.3 规则；取消置顶只清空 `pinned_at`，不改 `last_activity_at`。

### 8.5 会话页交互与展示规则

**首帧与加载**

- `Loading` 显示骨架（顶部栏占位 + 两个消息骨架），不显示空态闪烁；加载失败显示错误态与「重试」Intent，保留顶部返回。
- 加载成功后若消息为空（新对话）显示欢迎语与 3–4 个示例提示；示例仅填充/发送普通文本消息，不直接触发工具。

**时间线布局与滚动**

- Compose `LazyColumn`，消息以 `id` 为稳定 key，稳定 `@Immutable` UI 模型；流式更新只改变最后一个助手项，避免整列重组。
- 自动滚动仅在用户「贴近底部」时生效（距底部约 80dp 内）；用户上滑阅读旧消息后不再强制滚动，底部出现「有新内容 ↓」按钮，点击回到底部并恢复跟随。初始进入会话定位到底部；IME 弹出时若原本贴底则保持贴底。
- 滚动位置属于 UI 本地状态，不进入 Store；从详情返回列表再进入时重新定位到底部（首期不做阅读位置恢复）。

**消息气泡与操作**

- 用户消息右对齐、助手消息左对齐全宽文本区（Markdown）；图片以缩略图网格展示，点击进入全屏图片查看器（本地 UI 状态）。
- 助手消息完成后底部操作区：复制、分享、重新生成；用户消息长按/操作：复制、编辑。错误消息展示错误卡片（本地化原因 + 重试/打开设置等动作）；`STOPPED` 内容非空展示「已停止生成」，为空时显示细条不渲染空气泡。
- 消息操作在生成中受限：复制始终可用；编辑/重新生成在会话有活跃 run 时隐藏或禁用并提示先停止；错误重试在无活跃 run 时可用。
- 复制/分享通过 Intent 触发，Reducer 从当前 State 解析纯文本（`plain_text` 派生的导出文本，不包含隐藏元数据），产出 `CopyText` / `ShareText` Effect；分享使用系统分享面板，复制使用系统剪贴板并给出 Snackbar 确认。链接点击只允许 `http/https`，通过 Effect 交给系统浏览器或后续内置浏览器打开。
- 长按菜单与操作按钮的可点击区域不小于 48dp，提供内容描述与 TalkBack 自定义动作；流式追加不逐 token 播报，仅在生成完成/失败时通过局部 `liveRegion` 播报状态变化。

**Markdown 与富文本**

- 支持 GFM 常用子集：标题、粗斜体、删除线、有序/无序列表、引用、行内代码、围栏代码块（识别语言、横向滚动、复制按钮）、表格（横向滚动）、分隔线、http/https/mailto 链接；原始 HTML 不渲染，避免注入与样式破坏；裸链接自动识别为可点击链接。
- 流式渲染：对未闭合的代码块/表格做容错解析（按普通代码/文本展示直到闭合）；已稳定的块级 AST 以（块内容哈希 → 渲染结果）缓存，只重解析尾部变化块；解析频率与 UI 快照一致（约 50ms）但可对长文档降频到约 150–200ms；最终完成后做一次全量解析并替换缓存。
- 消息内容中的图片块优先显示本地压缩缩略图，不依赖网络重新下载；图片缺失时显示占位与重新选择提示，不崩溃。
- Markdown 渲染库通过统一 `MarkdownContent(text, state)` 封装，选择前评估许可证、包体、表格/代码高亮与流式解析性能（待决问题 O1）。

**输入区（Composer）**

- 顶部可移除的附件缩略图行（处理中显示进度/失败可移除），多行自适应输入框（最多约 6 行后内部滚动），字符不设硬上限但受上下文预算校验；发送按钮与停止按钮共用一个尾部位置：
  - 空闲且 `canSend`：发送可用；否则禁用并附带原因（空内容、生成中、模型未配置、附件处理中、超预算）。
  - 生成中（`GenerationUi.Busy` 且 `stopping=false`）：显示停止按钮，点击发送 `Intent.Stop`；`stopping=true` 时按钮禁用并显示加载态，直到终态事件。
  - 生成中仍可输入和编辑草稿，草稿与附件本地保存；但发送按钮不可用，避免同会话并发请求。
- 草稿持久化：`UpdateDraft` 经 300ms 防抖写入 `session_drafts`，发送/切换会话/页面 `onStop` 时强制 flush；发送成功事务中删除草稿，失败回滚时若输入框仍为空则恢复原文与附件选择。
- 编辑模式：`BeginEdit(userMessage)` 回填原文与附件到输入区，顶部显示「正在编辑消息」提示与取消；提交触发 `EditAndResend`，确认后旧分支隐藏；若生成中则不允许进入编辑。
- 新会话在未发送前没有数据库行：用户输入草稿同样按页面 ID 保存；首次发送由发送事务创建会话；若用户在未发送时离开，草稿保留但列表不显示空会话，可由「新建会话」重新生成新 ID（孤立草稿由后台清理，见 9.4）。
- 图片选择：`AddImageUris` 在 EffectHandler 中复制到应用私有目录、压缩、生成缩略图、执行本地 OCR、写入 `attachments`，完成后通过 Action 回灌 `ComposerUi`；单张失败给出可移除提示，不阻塞其他图片。模型不支持图像时按 6.7 处理。
- 首期仅提供模型选择入口与模型能力标签；`@` 提及、语音按钮后续接入。

**顶部栏与菜单**

- 返回、标题（点击或菜单进入重命名）、当前模型标签（点击切换会话模型，显示服务/模型展示名；模型未配置时显示「未配置模型」并引导去设置）、更多菜单：重命名、置顶/取消置顶、归档/取消归档、删除会话（弹确认框；生成中说明会先停止）。
- 标题自动更新时顶部栏平滑替换文本，不重置滚动位置；用户正在重命名弹窗中编辑时，自动标题不得覆盖弹窗内文本（弹窗草稿为本地输入，提交时以用户输入为准并写 `MANUAL`）。
- 会话级 `notice`（如存储异常）与模型未配置横幅位于时间线上方，可操作按钮触发对应 Intent/Effect，不遮挡输入区。

**空态与错误态**

- 列表：无会话显示引导新建；无搜索结果区分「没有匹配的会话」；归档筛选为空显示说明；错误态带重试。
- 未配置模型：允许查看本地历史会话与草稿；新对话展示配置引导按钮；发送被禁用并解释原因。
- 对话页加载失败不影响列表；顶部返回可用，重试按钮触发 `RetryLoad`。

### 8.6 State、本地状态与 Effect 的边界

| 类型 | 放置位置 | 例子 |
| --- | --- | --- |
| 需要跨重组、驱动展示或错误恢复的数据 | Store State | 消息列表、生成状态、发送按钮禁用原因、模型就绪提示、可重试错误、重命名弹窗 |
| 纯 UI 瞬时状态 | Compose 本地 `remember` / `rememberSaveable` | 滚动位置、输入框焦点与光标、图片查看器、代码块展开、弹窗内未提交文字 |
| 一次性对外动作 | `SessionEffect` / `SessionListEffect` | 跳转模型设置、系统分享、写剪贴板、Snackbar、打开外链 |
| 持久化事实 | Repository / Room | 会话、消息树、run、附件、草稿、摘要 |

判断原则：需要测试断言、需要从错误恢复或跨页面重建后仍有意义 → State；只影响当前视图且丢了也无业务后果 → 本地状态；执行一次就结束、不应在旋转后重放 → Effect。

### 8.7 重组与渲染优化

- State 与 UI 模型全部 `@Immutable`，集合使用不可变快照；`LazyColumn` 使用稳定 key，消息项接收最小必要字段和稳定 lambda，避免整个列表因输入草稿变化而重组。
- 输入草稿变化只影响 `ComposerUi`；流式快照只更新对应助手消息项；会话标题更新只更新顶部栏与列表对应项。
- Runtime 快照约 50ms 合并一次（约 20fps），对超过约 32k 字符的长回答自适应降低到 5–10fps；最终完成强制推送一次终态全量内容。
- Markdown 块级缓存与尾块局部解析；代码高亮仅对可见项执行，可延迟到滚动进入视口后计算；离屏消息释放解析 AST 缓存（以弱引用/有界 LRU 按最近使用保留约 50 条）。
- 避免在 Composable 中做排序、过滤、时间格式化重复计算：在映射层生成 `SessionListItemUi` 时预计算展示字段；相对时间如需定时刷新，仅在列表可见时按分钟更新局部状态。

---

## 9. 持久化、恢复与并发

### 9.1 写库时机

| 事件 | 写库内容 | 时机与事务 |
| --- | --- | --- |
| 首次发送 | 会话、用户消息、助手占位、run(CONNECTING)、`active_leaf`、会话状态、FTS、删草稿 | 单事务，提交成功后才发起模型请求 |
| 重试/重新生成/编辑重发 | 旧分支/尝试归档、新消息节点与 run、`active_leaf`、会话状态、FTS | 单事务，提交后启动 run |
| 流式检查点 | 助手消息 `content_json`、`plain_text`、`STREAMING`、run `last_checkpoint_seq` | 约每 500ms 或累计 ≥2KB 新文本时一次事务；单协程串行写 |
| 终态 | 消息状态/内容/错误/用量/模型快照、run 终态、会话状态、FTS、标题/摘要后续任务标记 | 单事务；终态位置先抢占条件更新 |
| 草稿 | `session_drafts` 文本与附件 ID | 300ms 防抖、切页与 `onStop` flush、发送时随事务删除 |
| 附件/OCR | `attachments` 行与 `message_attachments` | 选择时先写附件，发送时关联，失败/取消不关联 |
| 重命名/置顶/归档/删除 | 对应会话字段或级联删除 | 单事务；删除归档活跃会话前先取消 run |
| 标题/摘要 | `sessions.title` 或 `session_summaries` | 独立事务，CAS 更新，失败不影响主流程 |

### 9.2 流式检查点与节流

- 运行时在内存中用缓冲累积文本；每次快照发布与检查点解耦：发布约 50ms 一次，落库约 500ms 一次；文本量增长快时以累计 ≥2KB 提前触发检查点，避免进程突然死亡丢失过多内容。
- 检查点只更新当前活跃消息与 run 序号，不做 FTS 段落写入（每条消息终态时统一更新搜索索引，减少写放大）；FTS 更新在终态事务内完成。
- 终态事务必须把内存缓冲的尾部内容与最终状态一起提交，不能依赖上一次 500ms 检查点。
- 进程被强杀时最多丢失约 500ms 的模型输出，但用户消息、会话结构、已确认操作不会丢；重启后消息保留最后检查点内容并标记为中断。这是有界的合理取舍，写入 9.3 验收。

### 9.3 进程死亡与恢复

- 每个应用进程启动时生成 `processInstanceId`；Engine 创建 run 时写入 `owner_instance_id`。
- 进程启动后，`ConversationRuntime.recoverInterruptedRuns()` 幂等执行一次（在应用级 scope 启动，不阻塞首帧；对外暴露完成门闩，任何 `ConversationEngine` 变更入口在写入事务前都先等待它完成，避免旧进程遗留的活跃 run 触发唯一索引冲突；列表与会话详情同时观察恢复后的 DB 变化）：
  1. 查询所有活跃态 run（`QUEUED`/`CONNECTING`/`STREAMING`）且 `owner_instance_id != 当前实例`。
  2. 若 `cancel_requested_at` 非空：run → `STOPPED`，助手消息 → `STOPPED`（保留检查点内容），会话 → `IDLE`。
  3. 否则：run → `INTERRUPTED`，助手消息 → `FAILED` 并写入 `PROCESS_INTERRUPTED` 错误，部分内容保留；会话 → `FAILED`（列表显示「已失败」，用户可进入后重试）。
  4. 同一事务更新 `finished_at`、`updated_at` 与 FTS/纯文本（如有变化）。
- 恢复只处理当前进程启动前已存在的行；本进程新创建的 run `owner_instance_id` 与当前实例一致，不会被误判。
- 对话模式**不做自动续跑**：重启后不会自动向模型重新发请求（避免不可控计费与重复副作用），用户在消息上点击重试即可；服务商返回的中断部分仍可见。
- 任务模式后续扩展：`mode=TASK` 的 run 不在此处标记中断，交由任务引擎读取检查点与幂等标记后恢复或安全结束；文件/通知栏/悬浮球状态由任务模块复位。
- 多进程假设：当前应用为单进程；若未来引入多进程（如独立执行进程），`owner_instance_id` 需升级为带心跳租约的判定，不能仅凭实例 ID 不同判定死亡。

### 9.4 草稿与孤立数据清理

- 草稿表不设会话外键，支持尚未入库的新会话；发送事务中删除对应草稿；会话删除级联删除草稿。
- 后台低频清理（App 启动或工作线程空闲时）：删除 7 天前且无对应会话的孤立新会话草稿；删除未被任何消息或草稿引用的附件文件（宽限期 24 小时），并清理对应缩略图。
- 草稿保存失败不提示阻断（仅调试日志），因为草稿是辅助能力；但发送前若当前文本为空且草稿未成功保存，不影响已发送消息本身。

### 9.5 并发模型

- **每会话单写者**：应用级 `ConversationCommandExecutor` 按 `sessionId` 划分串行队列，同一会话的发送、停止、重试、删除等变更按提交顺序执行；`ConversationEngine` 内部再用 `sessionId → Mutex` 保护跨入口命令（例如通知栏/悬浮球后续直接调用 Engine），并与数据库部分唯一索引共同兜底。队列任务的生命周期属于应用，不随页面销毁而取消。
- **跨会话并发**：允许不同会话同时生成，全局 `Semaphore(3)` 限制同时进行的 Provider 流（默认值写入 `RuntimeLimits`，可调）；超出者在 `QUEUED` 等待并可在 UI 中停止，队列按 FIFO 启动，不阻塞其他会话的发送落库。
- **数据库**：Room + WAL，写操作经单一 IO 调度器/事务执行；避免长事务（模型调用绝不在数据库事务内）；检查点与终态事务都很短。
- **运行时**：每个活跃 run 一个子 `Job`（Runtime scope 的子协程），`runState` 用 `MutableStateFlow<RunSnapshot?>` 按会话保存在 `ConcurrentHashMap`；run 结束后从 map 移除，并清空对应 `runState`（置 null），避免无界增长。
- **取消**：Store 关闭只取消页面级 scope 与 UI 观测，不取消已提交给 `ConversationCommandExecutor` 的命令，也不触达 Runtime；应用进程结束时 Runtime scope 随之结束，下次启动按恢复流程处理。
- **共享**：页面重建后同一会话的多个 Store 若临时并存（例如配置变更瞬间），都从 Runtime/DB 读取同一事实；终态条件更新与序号规则保证不会出现两个不同终态写库。

### 9.6 删除、归档与清空

- 删除会话：确认后停止并等待活跃 run 终态（超时则强制取消 Runtime 协程并只提交一次 STOPPED）→ 删除 `sessions` 行（级联 messages、generation_runs、summaries、drafts、message_attachments、FTS 行）→ 清理仅属于该会话且无引用的附件文件与缩略图。全部成功才算删除完成；文件清理失败只留待后台 GC，不回滚数据库删除。
- 归档会话：若正在生成，确认后先停止生成再写入 `archived_at`；归档后在「已归档」筛选可见，可取消归档；归档不改 `last_activity_at` 原有语义之外的数据，不删除内容。
- 用户「清空全部会话」位于隐私中心（后续模块）：复用同一删除服务批量执行，先停止所有活跃 run，再分批事务删除并清理文件，避免长事务锁库。
- 删除立即对列表、搜索、标题任务生效：删除后标题任务 CAS 失败自动放弃；正在进行的摘要任务在提交前校验会话存在与摘要覆盖节点有效。

### 9.7 附件生命周期

- 选择图片时即复制到应用私有目录 `files/attachments/{sessionId}/{attachmentId}`，不依赖临时 URI 权限；记录缩略图路径、MIME、大小、SHA-256（同会话内可去重）、尺寸与 OCR 文本。
- 压缩策略：保留可读性的前提下限制长边（默认 2048px）并转码为 JPEG/WebP（透明图保留 PNG）；发送给模型前再按 Provider 限制转换/分块；缩略图仅用于 UI，不发送给模型。
- 归档/删除分支、编辑重发替换分支时，旧附件是否保留取决于是否仍被其他消息/草稿引用；后台 GC 按 24 小时宽限期清理。
- 图片内容属于用户主动选择的输入：在首次发送图片时通过 UI 提示当前模型服务商会收到图片；受隐私中心「截图上云」开关约束的是 Agent 自动截图，不等同于聊天中用户主动附加的图片（相关开关语义在隐私中心落地时统一确认，见待决问题 O3）。

---

## 10. 安全、隐私与权限

| 风险 | 设计措施 |
| --- | --- |
| API Key 泄漏到 UI/日志/崩溃 | 密钥仅在数据层 Keystore 解密后用于请求头；Intent、State、Effect、日志、错误对象均不含密钥；HTTP 错误日志仅记录状态码、服务商错误码与脱敏摘要；默认无遥测 |
| 提示注入 | 记忆、摘要、OCR 文本、未来工具/网页内容注入时标记为参考数据，不放入高优先级指令位置；模型输出不能改变工具风险策略（后续策略引擎独立于模型）；首期对话无副作用工具 |
| 模型推理链 | `reasoning_content` / `reasoning` 单独解析、缓冲与展示，落库为 `ContentBlock.Reasoning`；不进入 `plain_text`、不回传给模型，日志仅截断预览 |
| 数据库与本地文件 | Room + SQLCipher，密钥由 Keystore 保护；附件存应用私有目录，文件静态加密复用隐私中心统一方案；数据库导出/备份不包含明文 Key |
| 剪贴板与链接 | 仅在用户主动点击粘贴/打开时读取剪贴板；识别到链接只展示「是否总结」提示，用户确认后才发送；不后台轮询剪贴板 |
| 外部链接 | Markdown 链接只允许 `http/https/mailto`，禁止 `javascript:`、自定义危险 scheme；打开前交给系统或后续内置浏览器并做 URL 校验 |
| 通知/分享泄露 | 会话内容默认不出现在系统通知（对话首期无生成进度通知）；分享只导出用户选择的纯文本 |
| 应用切后台截屏 | 会话锁（预留 `locked` 字段）后续启用 `FLAG_SECURE`；会话锁、生物识别不在本期 |
| 恶意超长/畸形响应 | 单条消息长度与流式总时长有运行时上限保护（可由配置设定）；解析异常不崩溃并保留已接收内容；Markdown 不执行原始 HTML |
| 权限最小化 | 对话功能仅需网络与用户主动选择的图片访问；不请求无障碍/悬浮窗等 Agent 执行权限，未配置时自动降级为仅对话 |

---

## 11. 性能与体验指标

| 指标 | 设计目标 | 实现手段 |
| --- | --- | --- |
| 流式文本更新到界面 | 增量事件到达后 ≤50–80ms 可见 | 运行时约 50ms 合并快照、单 actor 更新、稳定 key 局部重组、块级 Markdown 缓存 |
| 点击停止到界面进入 stopping | ≤1 帧（同步 Reducer 更新） | Stop Intent 立即更新 `generation.stopping`，不等待网络 |
| 点击停止到终态落库并可重发 | ≤500ms | 立即取消 OkHttp Call/协程，`NonCancellable` 快速提交终态；无长事务 |
| 发送到用户消息可见/落库 | ≤50ms（不含模型网络） | 乐观 State 更新 + 单事务插入；不做同步模型探测/摘要阻塞发送 |
| 首 Token 延迟（应用侧额外开销） | 目标 ≤100ms（PRD 总指标 P50 ≤1.5s 主要取决于模型与网络） | 事务提交后立即发起连接；上下文装配与本地估算在请求前同步完成且不进行网络调用（除非预算内需同步摘要，首期用滑动窗口避免阻塞） |
| 会话列表搜索响应 | 输入防抖 250ms 后 ≤150ms（1,000 会话量级） | FTS5 索引 + 取消旧查询；不足 3 字符或 FTS 不可用时标题 `LIKE` 兜底并限制候选集 |
| 会话详情打开 | ≤150ms 显示 DB 快照（不含恢复扫描极端情况） | 按会话主键/索引查询 + 活跃路径 CTE；后台并行加载模型就绪态 |
| 内存 | 运行时流式缓冲与 Markdown 缓存有界；离屏会话释放 AST | 运行结束移除活跃 run；块缓存 LRU；图片按显示尺寸解码采样 |
| 长回答渲染 | 不阻塞主线程，长文档降频解析 | 自适应快照降频、分块 Markdown、代码高亮可见时计算 |

测试口径：上述应用侧指标通过基准宏测试/Compose 性能测试与 MockWebServer 可控流验证；PRD 的面板指标（首 token、任务成功率等）仍按 PRD 7.1 / 2.2 口径在真机与真实 Key 下评估。

---

## 12. 测试与验收

### 12.1 单元测试（纯 JVM）

- **Reducer**：每条 Intent/Event 在 Idle、Loading、Busy（stopping / 非 stopping）、Failed、未配置模型、附件处理中等状态下的迁移；重复 Snapshot 序号、旧 runId 事件、停止后完成事件、完成与失败竞态、重试/编辑后在 Busy 时再次点击的拦截；标题观察不覆盖弹窗输入等。
- **Store actor**：命令按会话串行执行顺序（Send → Stop）；Effect 只发一次；过期查询结果被丢弃；Store 关闭不取消 Runtime（用假 Runtime 验证）。
- **Engine + Runtime（假 Provider/内存仓库 + 虚拟时间）**：
  - 发送事务原子性与幂等（重复 clientMessageId、双击）；数据库唯一活跃 run 约束。
  - 流式快照 seq 单调、页面中途挂接收到全量快照、终态在 DB 提交后发出。
  - 停止：QUEUED/CONNECTING/STREAMING 各阶段取消，部分内容保留，终态唯一；停止与完成竞争。
  - 重试复用消息、attempt 递增、旧内容归档；重新生成/编辑后重发生成新分支且活跃路径上下文正确；旧分支不进入请求。
  - 进程重启恢复：模拟新 `processInstanceId`，验证 INTERRUPTED/STOPPED、部分内容、错误码与不自动重发。
  - 标题 CAS 与用户改名竞态；摘要覆盖节点不在活跃路径时不被注入；预算裁剪顺序与不截断当前输入。
- **SSE 与错误映射（MockWebServer/本地夹具）**：7.2 表中所有边界；UTF-8 跨块；200 携带 error JSON；流无终止标记；非流式回退；HTTP 状态码与错误码映射；取消时 MockWebServer 观察连接被关闭；日志/异常中无 Authorization 头与 Key。
- **搜索与 DAO**：标题/正文中文子串与英文混合查询、置顶排序、归档过滤、级联删除、FTS 更新；Room migration（导出 schema，逐版本迁移测试）。

### 12.2 UI 与集成测试

- Compose UI 测试（fake Store/假 Provider）：空态、加载、流式更新、停止按钮状态、错误重试、重新生成、编辑取消/提交、图片附件移除、未配置模型禁用原因、嵌套滚动与「回到底部」、TalkBack 语义关键节点。
- 端到端（MockWebServer 本地 SSE + 真实 Room 内存库）：发送 → 流式 → 停止/失败/重试 → 旋转 → 返回列表再进入 → 杀进程重建（Robolectric 模拟或仪器测试）。

### 12.3 验收清单（对应 PRD 与本文范围）

| 编号 | 验收场景 | 通过标准 |
| --- | --- | --- |
| AC-01 | 首次配置模型后新建会话发送一条文本 | 用户消息先落库；助手流式显示 Markdown；完成后标题自动生成；全程无需手写 Base URL/协议 |
| AC-02 | 流式生成中点击停止 | 500ms 内停止按钮恢复、不再新增内容；部分内容保留且标「已停止生成」；同一会话可立即再次发送 |
| AC-03 | 断网/流中途断开后重试 | 3 秒内出现可点击重试；不丢用户消息、不产生重复用户消息；重试使用新 attempt 并保留旧尝试记录 |
| AC-04 | 双击发送/页面旋转/返回再进入 | 只产生一条用户消息和一个活跃 run；重新进入后看到最新流式内容且无重复消息 |
| AC-05 | 重新生成与编辑后重发 | 生成新分支，旧回答/旧后续不出现在当前时间线和后续模型上下文；原用户消息不重复插入（编辑除外） |
| AC-06 | 进程在生成中被杀后重启 | 重启后不自动发请求；已落库用户消息与最近检查点部分内容可见，状态为中断/失败并提供重试 |
| AC-07 | 多会话管理 | 重命名、置顶、搜索中文正文、归档、删除全部生效；删除/归档生成中会话会先停止；列表排序与状态标签正确 |
| AC-08 | 模型未配置/密钥失效 | 页面可浏览历史与编辑草稿；发送禁用并说明原因；提供前往设置的入口；配置完成后返回可发送 |
| AC-09 | 图片输入与不支持视觉的模型 | 本地复制/缩略图/OCR 成功；视觉模型正常发送；文本模型提供仅 OCR 文本或阻止发送并说明，不静默丢失图片 |
| AC-10 | 安全与隐私 | 抓包仅访问用户配置的模型服务；State/日志/错误/数据库无可读 API Key；推理内容仅本地落库与展示，不回传模型；原始 HTML 不执行 |
| AC-11 | 性能基线 | 应用侧额外首 token 开销、停止响应、搜索延迟达到第 11 节目标；长回答滚动无明显掉帧（基准机实测记录） |

---

## 13. 交付顺序与风险

### 13.1 纵向切片计划

| 阶段 | 交付内容 | 退出标准 |
| --- | --- | --- |
| S1 地基 | Gradle 多模块骨架（`:app`、`:feature-session`、`:agent-core`、`:core-data`、`:providers`）、领域模型、Room Schema 与迁移测试、SQLCipher/FTS5 可行性验证、DI 绑定 | Schema 与不变量测试通过；SQLCipher 下 FTS5（或降级方案）实测确定 |
| S2 协议与引擎 | `ChatModelGateway` OpenAI 兼容流式、豆包/DeepSeek 预设解析、错误归一化、`ConversationEngine` + `ConversationRuntime` 发送/停止/检查点/终态、进程恢复、恢复扫描 | 用 MockWebServer 夹具通过 7.2/7.3 与 12.1 引擎测试；无常驻 UI 也可完成一次生成并正确落库 |
| S3 会话 MVI 与首联 | `SessionStore/Reducer/EffectHandler/ViewModel`、会话页骨架、文本发送与流式展示、停止、失败重试、基础 Markdown、空态/错误态 | AC-02、AC-03、AC-04 通过；Reducer 纯函数测试齐全；首帧与滚动基准达标 |
| S4 会话管理 | 会话列表 Store、新建（惰性入库）、重命名、置顶、搜索、归档、删除、标题后台生成、列表状态标签 | AC-01、AC-07 通过 |
| S5 富交互与打磨 | 重新生成、编辑后重发、复制/分享、草稿、图片附件与 OCR、上下文预算/摘要、无障碍基础与字符串资源化、性能优化 | AC-05、AC-06、AC-08、AC-09、AC-10、AC-11 通过 |
| S6 任务模式扩展（后续） | `TOOL` 内容块、`session_events`、任务状态机、时间线/确认卡片/暂停接管/检查点恢复、前台服务 | 按 PRD FR-01-03/04/05 与 FR-05 验收 |

> 首期建议先完成 S1–S4 即可提供可用的「流式纯对话 + 会话管理」版本；S5 补齐 PRD FR-01 对话 P0 的全部交互后再进入任务模式。

### 13.2 风险与对策

| 风险 | 影响 | 对策 |
| --- | --- | --- |
| 各兼容服务商 SSE 行为差异大（无 [DONE]、200 带错误、usage 缺失、末尾空 chunk） | 流中断误判、消息丢失 | 适配层统一规则 + 夹具回归；流式完成判定以 `finish_reason`/`[DONE]` 双条件；保留部分内容与明确错误码；能力探测 |
| SQLCipher 构建下 FTS5 trigram 不可用或中文分词效果差 | 搜索不可用或结果差 | S1 先做真实构建验证；不可用时降级 `LIKE`（标题优先 + 消息扫描上限），接口不变；后续评估独立搜索索引 |
| 流式高频更新导致 Compose/Markdown 卡顿 | 滚动掉帧、输入延迟 | 50ms 快照合并 + 长文档降频 + 块级缓存 + 稳定 key；必要时仅把流式文本拆为 Store 外独立 `StateFlow`（不改变整体 MVI） |
| 取消、终态竞争产生重复写或状态回退 | 消息状态错乱、疑似重复计费 | DB 条件更新抢占终态 + 部分唯一索引 + runId/seq 过滤；竞态场景列入必测用例；不自动重放已建立流 |
| 进程被杀丢失最近部分输出 | 用户看到回答截短 | 500ms/2KB 检查点边界写入测试；重启保留部分内容并标中断，一键重试；用户消息先落库 |
| 任务模式演进导致对话模型被推翻 | 返工 | 消息树、`ContentBlock` 版本化、`RunStatus`/`RuntimeEvent` 预留工具块与事件表；引擎与 Store 扩展而非重写 |
| MVI 样板降低小改动效率 | 交付变慢 | 契约集中在 feature 模块；Reducer 按功能拆分小函数；共享基类只保留 actor 循环；避免全局 Store |
| 图片输入与视觉/OCR 能力组合复杂 | 体验不一致或误发 | 能力标签驱动 UI；不支持的模型明确降级或阻止；OCR-only 需用户确认；发送前可见附件与模型 |
| 模型配置、密钥管理与设置模块耦合 | 联调阻塞 | 通过 `observeReadiness`/`ModelRef` 端口隔离；页面用假 Gateway 可独立开发测试 |

---

## 14. 待决问题

| 编号 | 问题 | 影响范围 | 建议与决策方式 |
| --- | --- | --- | --- |
| O1 | Markdown 渲染库选型（许可证、表格/代码高亮、流式解析性能、包体） | 8.5、11、依赖许可证扫描 | S3 前做小型对比 spike，优先 Apache-2.0/兼容许可、支持块级解析与自定义代码块；以封装接口隔离，可替换 |
| O2 | SQLCipher + FTS5 trigram 在目标 Android 版本与 ABI 上是否可用 | 5.3、9.6、AC-07 | S1 用目标库版本在真机/模拟器验证；不可行时启用 `LIKE` 降级并评估独立 FTS 方案 |
| O3 | 对话中「截图上云」开关与用户主动附加图片的关系 | 6.7、9.7、隐私中心 | 隐私中心设计评审统一口径；首期至少做到首次附加/发送图片时明示服务商与数据类别，不与 Agent 截图开关混淆 |
| O4 | 豆包/DeepSeek 预设的具体 Model ID、视觉模型与最大输出默认值（对应 PRD Q3） | 6.7 预算、7 请求参数、就绪提示 | 发布前由预设数据文件锁定并做真实 Key 连通验证；不在代码中硬编码模型名 |
| O5 | 后台继续生成是否启用前台服务 | 4、9.3、Android 后台限制 | 首期采用进程内 Runtime（进程被杀则中断可重试）；若产品要求切后台长回答必完成，再以 `GenerationHost` 接口接入前台服务与通知，不改变 Engine/MVI 结构 |
| O6 | 分支版本切换器（v1/v2）的展示形态与是否需要 | 5.2、8.5 | 数据层已保留分支；P1 评估用户需求后实现，不阻塞首期 |
| O7 | 全局并发流上限默认值与长回答字符/时长保护阈值 | 6.4、9.5、10 | 首期默认并发 3、单条回答保护上限走 `RuntimeLimits` 配置；联调真实模型后按成本与体验调整 |

---

## 附录 A 术语

| 术语 | 含义 |
| --- | --- |
| Store | MVI 中承载 State、串行处理 Action 并执行 Reducer 的对象，本设计中每个页面一个 |
| Intent | 用户或界面输入的意图，进入 Store 的唯一入口 |
| Action | Store actor 内部流转的统一动作，包含 UI Intent（已装饰）、引擎事件、命令结果与观测结果 |
| Reducer | 纯函数 `(State, Action) → (State, Commands)` |
| Effect | 写给界面的一次性动作（分享、复制、跳转设置、Snackbar），不进入 State |
| Run / Attempt | 一次模型生成运行；重试在同一助手消息上产生新的 attempt |
| 活跃路径 | 从 `sessions.active_leaf_id` 回溯到根得到的当前展示与上下文消息路径 |
| 检查点 | 流式过程中写入数据库的最新部分内容与序号，用于崩溃后恢复 |
| Runtime | 应用级会话运行时，负责活跃 run 的网络流、快照、取消、落库与恢复 |
