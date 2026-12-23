# AndroidClaw 操作其他 App 技术设计（对话式设备执行引擎）

| 项目 | 内容 |
| --- | --- |
| 文档 | 操作其他 App 技术设计（Conversational Device Execution Engine / App Operation） |
| 文档版本 | **v2.0（对话式重构）** |
| 日期 | 2026-12-23 |
| 关联文档 | `docs/PRD.md`（v1.2，FR-01 / FR-03 / FR-05 / FR-08 / FR-11）、`docs/SESSION_TECH_DESIGN.md`（v1.0）、`docs/SSE_STREAMING_UI_PIPELINE.md`（v1.0） |
| 需求范围 | FR-05「操作其他 App」全量；FR-01-03/04/05 对话与任务融合；FR-08 安全策略；FR-11 重点 App 适配的执行侧支撑 |
| 架构决策 | **会话即控制台**：自然语言在对话框内直接驱动「目标 App 解析 → 自动启动 → 观察-行动闭环」，操作记录以内容块形式实时写入同一条助手消息；执行引擎沿用 v1.0 的分层混合架构，但不再要求任何任务级配置 |
| 状态 | 设计完成，待评审 |

---

## 1. 结论摘要

1. **彻底取消「配置式执行」，改为「对话即操作」。** 用户在聊天框里说「帮我在美团点一杯咖啡」，系统自动完成：识别目标 App「美团」→ 启动美团 → 在美团内搜索/选品/加购 → 输出操作记录 → 在支付/下单边界交还用户。**不需要**进入独立执行页、**不需要**填包名、**不需要**手动先打开 App、**不需要**预处理适配包、**不需要**先点「任务模式」再确认「要我帮你操作吗」。
2. **单一入口与单一运行时。** 删除 `ExecutionScreen` 与「执行」悬浮按钮，把 `DeviceExecutionEngine` 从并行运行时收敛为 `ConversationRuntime` 内的一个执行阶段（`TaskRun`）。对话流式输出与设备操作共用同一条 `RunId`、同一棵消息树、同一套取消/检查点/恢复机制，避免 v1.0/M0 中「聊天运行时」与「执行运行时」两套状态各自为政。
3. **新增免配置的两层前置能力：`AppResolver` + `AppLauncher`。** 基于本机 `PackageManager` 构建已安装应用索引（名称 + 内置品牌别名 + 拼音/简称），由本地规则完成 App 消歧，置信度不足时在**对话中**澄清（「你想用美团、瑞幸还是星巴克？」），而不是跳配置页；再由 `AppLauncher` 显式 Intent 启动并等待无障碍窗口事件确认前台就绪，把「已打开美团」作为第一条操作记录写进对话。
4. **操作记录 = 对话内容，不是独立日志页。** 扩展 `ContentBlock`，新增 `OperationStep` / `TaskCard` / `Confirmation` / `Handoff` 四类块。每一步的「用户可读摘要 + 执行层 + 结果 + 耗时」在发生的瞬间追加到当前助手消息并流式展示，可折叠查看详情、可随会话持久化与回放。`thought` 与原始屏幕内容不进入对话；操作块不进入 `plainText`，避免撑爆后续模型上下文。
5. **风险边界与交互形态不变，但呈现位置内联。** L2 确认卡片、L3/登录/验证码/风控接管卡片、急停与「我来操作」都直接嵌在对话消息里；后续的文字（「停」「暂停」「我来操作」「改成大杯」「继续」）走同一条 `Intent.Send` 通道，由运行时按「控制命令 / 挂起任务的续接输入 / 新任务」分流。
6. **「零配置」不等于「零授权」。** 一次性系统授权（无障碍服务、悬浮窗、通知、可选截图上云开关）与用户自己的模型 API Key 仍保留；取消的是**每个任务、每个 App 的配置动作**。执行引擎本身按通用树/视觉模式开箱可跑，声明式适配包降级为可选加速项，美团因此无需预先适配即可执行。
7. **对「点一杯咖啡」给出诚实的能力边界。** 自动完成「启动 → 搜索 → 选品 → 加购 → 进入结算页」，在「提交订单 / 支付 / 支付密码」等 L3 动作前停止并内联交还用户，完成后用户回复「继续」即可接着执行或结束。这与 v1.0 的语义升级规则及 PRD 的 L3 禁令一致。

---

## 2. 相对 v1.0 / M0 的核心变更

### 2.1 变更对照

| 维度 | v1.0 / M0 现状 | v2.0 对话式设计 |
| --- | --- | --- |
| 入口 | 聊天页右下角「执行」FAB → 独立 `ExecutionScreen`；`MainActivity.kt:84` / `ExecutionScreen.kt:37` | 无独立入口，直接在 `SessionScreen` 对话框输入自然语言 |
| 目标 App | 手动填写「目标应用包名」`ExecutionScreen.kt:48` | `AppResolver` 从话语自动解析，歧义时在对话中澄清 |
| 启动 App | 明确提示「不启动目标 App，请先手动打开」`ExecutionScreen.kt:75` | `AppLauncher` 自动启动并等待前台就绪 |
| 触发方式 | 手动点「开始执行」，入参 `start(goal, targetPackage)` `DeviceExecutionEngine.kt:44` | `ConversationEngine.send()` 自动判定任务意图并直接启动 |
| 执行状态 | `ExecutionStatus.message` 单行文本，仅在执行页显示 | `OperationStep` 内容块实时写入助手消息，随对话滚动/回放 |
| 运行时 | `ConversationRuntime` 与 `DeviceExecutionEngine` 两条独立链路、两套状态 | 统一为 `ConversationRuntime` + `TaskRun`，共享 `RunId`、取消、检查点 |
| 人机协作 | 页面内暂停/继续/停止按钮 + 悬浮球 | 对话内确认/接管卡片 + 自然语言控制指令 + 悬浮球/通知，命令通道合一 |
| 适配包 | 重点 App 适配包作为适配基础 | 通用引擎开箱即用；适配包仅作可选提速与风控规则补充 |
| 模式切换 | PRD FR-01-03「检测到行动意图主动询问要我帮你操作吗」 | 直接执行 L0/L1；仅风险动作确认，取消模式切换摩擦 |

### 2.2 保留不变的部分

v1.0 中关于**三层混合执行引擎**（结构化能力 → 无障碍树 → 视觉兜底）、**统一动作原语**、**观察-行动闭环与循环检测**、**确定性策略引擎与语义升级**、**提示注入防护**、**检查点与幂等**、**悬浮球急停**的设计全部保留，作为 v2.0 的执行内核。本文聚焦「如何由一句话触发、如何自动启动目标 App、如何把执行过程变成对话内容」，内核细节沿用 v1.0 第 5–10 章。

### 2.3 为什么不保留「任务模式」开关

M0 把「聊天」与「执行」拆成两个页面、两个运行时，用户必须先决定「我要执行任务」并手工填写上下文，这与「一句话办事」的产品目标冲突。v2.0 将模式判定下沉为运行时的**意图路由**：同一条消息可以是纯回答、也可以是带设备操作的回答；回答形态由内容块决定，用户感知上始终只有一个对话框。

---

## 3. 产品交互契约：一句话启动

### 3.1 典型对话实录（「帮我在美团点一杯咖啡」）

以下为期望的用户可见对话，操作记录随执行实时逐条出现（而非任务结束后一次性输出）：

```
用户：帮我在美团点一杯咖啡

助手：  ┌ 任务卡 · 在美团点一杯咖啡 · 状态：执行中
        │ ✓ 已识别应用「美团」，正在启动
        │ ✓ 已打开美团首页
        │ ✓ 点击顶部「搜索」
        │ ✓ 输入「咖啡」并搜索
        │ ✓ 打开「瑞幸咖啡（XX 店）」→ 选择「生椰拿铁 / 大杯 / 冰」
        │ ✓ 加入购物车，进入结算页
        │ ⏸ 需要你确认：提交订单与支付涉及资金，我不会自动完成。
        │   请核对商品与收货地址后在美团完成下单支付，完成后回复「继续」。
        └ 结果：已选好咖啡并停在结算页，等待你支付

用户：付好了，谢谢
助手：好的，已结束本次任务。需要我记住「咖啡默认点生椰拿铁、大杯、冰」吗？
```

过程中若用户随时说「停」「暂停」「我来操作」，立即生效；若首次未指明品牌（「帮我点一杯咖啡」），助手不猜 App，直接在对话里问「你想用美团、瑞幸还是星巴克？」，用户回「美团」即从解析阶段继续，全程无配置页。

### 3.2 免配置清单与授权边界

| 过去需要用户做的 | v2.0 处理 |
| --- | --- |
| 点「执行」进入独立页面 | 删除；对话即入口 |
| 填写目标应用包名 | 本地应用索引 + 模型辅助消歧自动解析 |
| 手动先打开目标 App | `AppLauncher` 自动启动并校验前台 |
| 为每个 App 编写/启用适配包 | 通用树/视觉引擎开箱可跑；适配包可选 |
| 手动输入「任务目标 + 目标包名」两段文本 | 一句话包含目标与 App 即可 |
| 切到任务模式并二次确认「要我帮你操作吗」 | 意图路由自动判定，仅 L2/L3 确认 |

**仍需的一次性授权（非任务级配置）：** 无障碍服务（树/手势基座）、悬浮窗与通知（确认与急停）、可选「截图上云」开关（视觉兜底）、用户自配的模型 API Key。首次引导按 PRD FR-08-01 分能力说明用途与降级即可，不再与应用操作绑定。

---

## 4. 总体架构与数据流

### 4.1 分层架构

```
┌──────────────────────────────────────────────────────────────────────────┐
│ 唯一入口：SessionScreen 对话框（含流式回答 + 实时操作记录 + 内联确认/接管）    │
│  （删除 ExecutionScreen 与「执行」FAB；悬浮球/通知为同一命令通道的旁路入口）    │
├──────────────────────────────────────────────────────────────────────────┤
│ 表现层 MVI：SessionStore / SessionReducer / SessionUiModels                │
│  ContentBlock.UI：Text · Reasoning · OperationStep · TaskCard ·           │
│                   Confirmation · Handoff                                 │
├──────────────────────────────────────────────────────────────────────────┤
│ 领域层 agent-core（纯 Kotlin）：ConversationEngine / ConversationRuntime    │
│  ├─ IntentRouter：CHAT / APP_TASK / CONTROL / RESUME_SUSPENDED            │
│  ├─ TaskRun（挂在一条助手消息上的执行阶段，状态机 + 工作记忆 + 检查点）       │
│  └─ OperationSink：把执行事件映射为 ContentBlock 写回同一消息               │
├──────────────────────────────────────────────────────────────────────────┤
│ 能力层：AppResolver（免配置应用解析） · AppLauncher（自动启动 + 前台就绪）     │
│  ExecutionLoop / LayerRouter / ActionProvider / RiskPolicyEngine          │
│  （三层执行：结构化 → 无障碍树 → 视觉；动作原语与策略引擎沿用 v1.0）          │
├──────────────────────────────────────────────────────────────────────────┤
│ 平台层：PackageManager · AccessibilityService · MediaProjection · 悬浮窗   │
│         前台服务 · 通知 · Keystore · Room（messages.content_json / events）│
└──────────────────────────────────────────────────────────────────────────┘
```

### 4.2 关键时序（一句话到操作记录）

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户（对话框）
    participant S as SessionStore (MVI)
    participant E as ConversationEngine
    participant R as ConversationRuntime / TaskRun
    participant AR as AppResolver + AppLauncher
    participant L as ExecutionLoop (树/视觉)
    participant P as RiskPolicyEngine
    participant D as Room (消息树 / 检查点)

    U->>S: Intent.Send("帮我在美团点一杯咖啡")
    S->>E: send(cmd)（与发消息完全相同的入口）
    E->>D: TX：用户消息 + 助手占位(含 TaskCard) + run(TASK)
    E->>R: launch(RunSpec(task))
    R->>AR: resolve("美团")
    AR-->>R: Resolved("美团", com.sankuai.meituan)
    R-->>S: OperationStep(RESOLVE, "已识别应用「美团」")
    R->>AR: launch(pkg) 并等待窗口就绪
    AR-->>R: Ready(pkg, 首页快照)
    R-->>S: OperationStep(LAUNCH, "已打开美团首页")
    loop 每步：观察 → 决策 → 策略 → 执行 → 回读
        R->>L: step(goal, screenSummary, memory)
        L-->>R: UiAction + 用户可读步骤摘要 + 执行层
        R->>P: check(action, 目标语义, 前台包名)
        alt AUTO
            R->>L: execute(action)
            L-->>R: ActionResult
            R-->>S: OperationStep(EXECUTE, 摘要, 层, 结果)
            R->>D: 检查点（runId/stepIndex/工作记忆/幂等键）
        else CONFIRM (L2)
            R-->>S: Confirmation(待确认卡片)，挂起 run
            U->>S: Intent.ResolveConfirmation(允许一次)
            S->>R: 恢复执行
        else FORBID / HANDOFF (L3/登录/风控)
            R-->>S: Handoff(交还卡片)，暂停 run
            U->>S: Intent.Send("付好了") → RESUME_SUSPENDED
        end
    end
    R-->>S: OperationStep(REPORT, 最终结果) + TaskCard(状态=完成/部分完成)
    R->>D: TX：助手消息终态、run 终态、FTS、审计
```

### 4.3 模块边界与依赖方向

| 模块 | 新增/改动职责 | 依赖约束 |
| --- | --- | --- |
| `:agent-core` | `ContentBlock` 扩展四类操作块；`IntentRouter`、`TaskRun`、`TaskPhase`、`OperationSink`、`AppResolution` 端口；`RunSnapshot` 携带块列表 | 仍为纯 Kotlin，不依赖 Android Framework / Room / `execution` |
| `:execution` | `AppResolver` / `AppLauncher` 实现（Android 侧）、`DeviceBridge` 增加 `launchPackage` 与前台就绪等待；`ExecutionLoop` 输出结构化步骤事件而非 `ExecutionStatus` 单行文本 | 实现 `agent-core` 端口；不再对外暴露独立启动页 API |
| `:feature-session` | 渲染操作块、内联确认/接管卡片、对话内控制；`SessionIntent` 增加确认决策 | 只依赖 `agent-core` |
| `:app` | 删除 `ExecutionScreen` 与 FAB；`AndroidClawApp` 组装 `AppResolver`/`AppLauncher`；前台服务与悬浮球绑定到活跃 `TaskRun` | Composition Root |
| `:core-data` | `messages.content_json` 存操作块（无需新表）；`session_events` 记审计；检查点复用现有事务 | 依赖 `agent-core` |

---

## 5. 意图路由与会话级统一运行时

### 5.1 从「双模式」到「单一运行时 + 路由」

保留 `ConversationEngine` 作为命令入口、`ConversationRuntime` 作为应用级唯一活跃 run 管理者（见 `docs/SESSION_TECH_DESIGN.md` 6.1–6.2），在运行时入口前增加纯领域服务 `IntentRouter`：

```kotlin
enum class IntentKind { CHAT, APP_TASK, CONTROL, RESUME_SUSPENDED }

sealed interface RoutedIntent {
    data class Chat(val text: String) : RoutedIntent
    data class AppTask(val goal: String, val utterance: String) : RoutedIntent
    data class Control(val command: ControlCommand) : RoutedIntent
    data class ResumeSuspended(val sessionId: SessionId, val text: String) : RoutedIntent
}

interface IntentRouter {
    suspend fun route(
        utterance: String,
        activeRun: ActiveRunView?,     // 是否有活跃/挂起的 TaskRun
        recentContext: List<String>,
    ): RoutedIntent
}
```

分流顺序（先确定性、后模型，避免每轮多一次模型往返）：

1. **活跃任务优先**：存在挂起的 `TaskRun`（等待澄清 / 等待确认 / 等待接管）时，除控制命令外一律走 `RESUME_SUSPENDED`；例如「美团」是对「你想用哪个 App」的回答，「改成大杯」是对当前任务的修改，「付好了」是接管结束信号。
2. **控制命令**：本地正则 + 短词表命中「停 / 停止 / 暂停 / 继续 / 我来操作 / 取消」→ `CONTROL`，不调用模型，与悬浮球/通知栏命令汇入同一 `ControlCommand` 枚举，保证 ≤1s 生效。
3. **行动意图**：本地关键词（打开/启动/帮我点/发消息/搜一下/下单/查一下…）+ 已知 App 名命中，或由规划模型对短句做一次性分类（可与首轮规划合并，不额外增加 RTT）→ `APP_TASK`。**不再向用户询问「要我帮你操作吗」**；L0/L1 直接执行，L2/L3 由策略引擎内联确认/接管。
4. **其余**：`CHAT`，沿用现有流式回答链路。

> 误判兜底：若 `APP_TASK` 在解析阶段无法定位目标 App 或动作，在对话中转为澄清/回答，不产生设备动作；纯聊天误判为任务的概率通过本地行动动词门槛压低，且首步动作前必有 `TaskCard` 展示目标，用户可立即说「停」。

### 5.2 TaskRun 状态机

`TaskRun` 从属于一条助手消息和一个 `RunId`，与 `RunStatus` 的活跃/终态语义对齐：

```
RESOLVING ──(Resolved)──> LAUNCHING ──(Ready)──> EXECUTING
    │                         │                     │
    ├─(Ambiguous/NotInstalled)├─(LaunchFailed)       ├─(CONFIRM)──> WAITING_CONFIRM ─┐
    ▼                         ▼                     ├─(L3/风控/登录)─> WAITING_USER ─┤
WAITING_USER(澄清)        FAILED/WAITING_USER       └─(Done/Fail/取消)─> REPORTING ──┤
                                                                                    ▼
                                                                       COMPLETED / PARTIAL / STOPPED / FAILED
```

- 所有挂起态（`WAITING_USER` / `WAITING_CONFIRM`）持久化到检查点；用户下一条消息或确认决策使 run 重新进入 `RESOLVING`（澄清后）或 `EXECUTING`（确认/接管后），**不新建会话、不新建 run**。
- 恢复时先重抓当前屏幕快照再继续规划，避免用户手动操作后界面已变导致误触（与 PRD FR-05-08「我来操作」一致）。
- `RunSnapshot` 扩展为携带累积内容块，供 MVI Store 以稳定 `id` 增量渲染：

```kotlin
data class RunSnapshot(
    val sessionId: SessionId,
    val runId: RunId,
    val assistantMessageId: MessageId,
    val attemptNo: Int,
    val seq: Long,
    val phase: RunStatus,
    val content: String,                       // Text 块累积文本（兼容现有逻辑）
    val blocks: List<ContentBlock> = emptyList(), // 全量内容块：Text/OperationStep/TaskCard/Confirmation/Handoff
    val taskPhase: TaskPhase? = null,
    val pendingConfirmationId: String? = null,
    val startedAt: Long,
    val firstTokenAt: Long?,
)
```

节流策略沿用 `SSE_STREAMING_UI_PIPELINE.md`：文本 token 约 50ms 合并；**`OperationStep` 等离散事件立即发布**，保证「点了一下 → 对话里立刻出现一条记录」的体感。

---

## 6. 免配置目标 App 解析与自动启动

### 6.1 AppResolver：从话语到包名

全部在本地完成，不要求用户配置，也不默认上云应用列表：

```kotlin
interface AppResolver {
    suspend fun resolve(utterance: String, context: ResolutionContext): AppResolution
}

sealed interface AppResolution {
    data class Resolved(
        val appName: String,
        val packageName: String,
        val confidence: Float,
        val matchedBy: MatchSource,   // EXACT_NAME / ALIAS / PINYIN / FUZZY / CONTEXT
    ) : AppResolution
    data class Ambiguous(val candidates: List<AppCandidate>) : AppResolution
    data class NotInstalled(val appName: String, val suggestedPackage: String?) : AppResolution
}
```

解析流水线（按命中即停，本地纯计算，毫秒级）：

1. **已安装应用索引**：`PackageManager.queryIntentActivities(ACTION_MAIN, CATEGORY_LAUNCHER)` + `ApplicationInfo.loadLabel()`，构建「应用名 / 小写 / 去空格 / 拼音全拼与首字母」内存索引；仅在进程启动时构建一次，包安装/卸载广播增量更新。只索引可启动应用，天然保证解析结果可启动。
2. **内置品牌别名表（非用户配置）**：随应用发布、社区可 PR 维护，例如 `美团 / 美团网 / 美团点餐 → com.sankuai.meituan`、`微信 / WeChat → com.tencent.mm`、`抖音 → com.ss.android.ugc.aweme`、`小红书 / RED → com.xingin.xhs`、`瑞幸 / 瑞幸咖啡 → com.luckincoffee`、`星巴克 → com.starbucks.cn`。别名命中后用 `PackageManager` 校验真实安装，未安装则保留为 `NotInstalled` 的 `suggestedPackage`。
3. **匹配与打分**：精确名称 > 别名 > 包含 > 拼音/首字母 > 编辑距离模糊；叠加「当前对话/历史任务中提及过的 App」作为弱上下文加权，使「打开它」「还是在刚才那个 App 里搜」可解析。
4. **歧义处理**：命中多个候选且置信度差小于阈值（如「点一杯咖啡」未指明 App，或「打开美团」同时命中美团与美团外卖）→ 返回 `Ambiguous`，由运行时输出对话澄清：**「你想用哪个 App？」+ 候选按钮/文字**，用户回复即续接，**不跳转任何配置界面**。
5. **未安装**：输出「没有找到美团，需要我打开应用商店安装吗？」，经用户确认后跳转 `market://details?id=com.sankuai.meituan`，不自动下载安装（安装属 L3）。
6. **模型兜底**：本地规则未命中但话语中可能隐含 App（如「点杯小蓝杯」）→ 由规划模型结合已安装应用清单输出候选包名，再做一次包名存在性校验；仍不确定则澄清。

### 6.2 AppLauncher：自动启动与前台就绪判定

```kotlin
interface AppLauncher {
    suspend fun launch(packageName: String): LaunchOutcome
}

sealed interface LaunchOutcome {
    data class Ready(val packageName: String, val initialSnapshot: ScreenSnapshot) : LaunchOutcome
    data class NeedsUserAction(val reason: String) : LaunchOutcome // 登录/权限/广告等交还
    data class Failed(val reason: String) : LaunchOutcome
}
```

- 通过 `context.packageManager.getLaunchIntentForPackage(pkg)` + `FLAG_ACTIVITY_NEW_TASK` 启动；可选 DeepLink（`AppLauncher` 与 v1.0 的 L0 结构化能力共用 Intent 通道）。
- **前台就绪判定**：订阅无障碍 `TYPE_WINDOW_STATE_CHANGED` / `TYPE_WINDOW_CONTENT_CHANGED`，等待 `rootPackageName == pkg` 且首帧节点树/截图可读（冷启动超时 15s，热启动 5s）；期间忽略启动页/开屏广告窗口。
- 若启动后落在登录页、系统授权弹窗、隐私协议页 → 输出 `Handoff` 交还卡片（「美团需要你先登录，登录完回复『继续』」），**不代点「允许」、不代填账号密码**。
- 就绪后把首帧快照作为 `ExecutionLoop` 的初始观察，并记录第一条操作块「已打开美团」，避免启动阶段被算作任务步数或误触。

### 6.3 动作原语补充

沿用 v1.0 第 6 章的统一动作原语，新增/提升两个原语以支撑零配置流程：`launch_app(packageName)`（由 `AppLauncher` 执行，风险 L0，黑名单校验）、`resolve_app(utterance)`（解析阶段内部步骤，非 UI 动作）。`ExecutionLoop` 的入口不再接收 `targetPackage` 字符串，改为接收 `TaskRunSpec(goal, packageName, workingMemory)`，并在每步校验前台包名与 `packageName` 一致（防误触，PRD FR-05-05）。

---

## 7. 操作记录即对话内容

### 7.1 内容块扩展

在 `agent-core/src/main/kotlin/com/androidclaw/agent/core/model/Content.kt` 现有 `Text` / `Image` / `Reasoning` 基础上扩展（均为版本化 JSON，向后兼容，旧版本遇未知块降级为不可编辑提示）：

```kotlin
@Serializable @SerialName("task_card")
data class TaskCard(
    val id: String,
    val goal: String,
    val appName: String?,
    val packageName: String?,
    val status: TaskCardStatus,      // RUNNING / WAITING_USER / COMPLETED / PARTIAL / STOPPED / FAILED
    val stepCount: Int = 0,
    val startedAt: Long,
    val finishedAt: Long? = null,
    val summary: String? = null,
) : ContentBlock

@Serializable @SerialName("operation_step")
data class OperationStep(
    val id: String,
    val phase: TaskPhase,            // RESOLVE / LAUNCH / EXECUTE / REPORT
    val stepIndex: Int? = null,
    val title: String,               // "点击「搜索」" / "输入「咖啡」并搜索"
    val detail: String? = null,      // 面向用户的补充说明，如目标控件描述
    val layer: OperationLayer? = null, // STRUCTURED / TREE / VISION
    val status: StepStatus,          // RUNNING / DONE / FAILED / SKIPPED
    val durationMs: Long? = null,
    val timestamp: Long,
) : ContentBlock

@Serializable @SerialName("confirmation")
data class Confirmation(
    val id: String,
    val title: String,
    val description: String,         // "在美团确认下单：生椰拿铁 大杯 ¥19.9"
    val riskLevel: RiskLevel,        // L2
    val status: ConfirmStatus,       // PENDING / APPROVED / REJECTED / TIMEOUT
    val expiresAt: Long?,
) : ContentBlock

@Serializable @SerialName("handoff")
data class Handoff(
    val id: String,
    val reason: HandoffReason,       // L3_ACTION / LOGIN / CAPTCHA / OTP / RISK_CONTROL / PERMISSION
    val message: String,             // "支付需你亲自完成，完成后回复「继续」"
    val resumeHint: String = "继续",
) : ContentBlock
```

### 7.2 写入、展示与上下文隔离

- **写入**：`OperationSink` 运行在 `ConversationRuntime` 侧，把 `AppResolution`、`LaunchOutcome`、`ExecutionLoop` 的每步结果、`RiskPolicyEngine` 的确认/拒绝决策统一转为内容块，追加到当前助手消息的 `MessageContent.blocks`，经 `RunSnapshot` 发往 MVI Store；终态事务一次性落库。
- **展示**：Compose 以 `LazyColumn` + 稳定 `id` 增量渲染；`TaskCard` 置顶显示总目标与状态，`OperationStep` 以紧凑时间线逐条出现（✓/⏸/✗ + 标题 + 可展开详情：执行层、耗时、目标控件），`Confirmation` / `Handoff` 渲染为可操作卡片。步骤块上限（默认最近 60 条 + 折叠汇总），防止长任务拖慢重组。
- **不污染模型上下文**：沿用 `MessageContent.toPlainText()` 只取 `Text` 块的规则，操作块不进入 `plainText`，因此不进入对话历史回传、不进入 FTS 搜索、不参与复制导出；模型每步只看到 `TaskWorkingMemory`（目标、计划、最近 3 步动作、当前屏幕摘要、约束），与 v1.0 第 7.2/8 章一致。这样「点一杯咖啡」即使产生 20 条操作记录，也不会让后续对话上下文膨胀。
- **审计分离**：完整逐步审计（含执行层、包名、结果、截图路径）仍写 `session_events` / 审计日志，与面向用户的操作块解耦；`thought`、原始 UI 树、截图原文永远不出现在对话里。

### 7.3 MVI 契约增量

```kotlin
sealed interface SessionIntent {
    // 现有 Send / Stop / ... 保持不变
    data class ResolveConfirmation(val confirmationId: String, val approve: Boolean) : SessionIntent
    data class HandoffContinue(val handoffId: String) : SessionIntent
}

sealed interface UiCommand {
    // 现有命令保持不变
    data class ResolveConfirmation(val sessionId: SessionId, val runId: RunId, val confirmationId: String, val approve: Boolean) : UiCommand
}
```

- `Send` 文本不变，由 `IntentRouter` 决定是普通发送、控制命令还是续接挂起任务；因此「追加指令」「澄清」「接管后继续」在 UI 上全都是**在同一个输入框里说话**。
- 状态真相仍在数据库/运行时（遵循 `SESSION_TECH_DESIGN.md` 3.4/8.3）；Store 的 `SessionUiState` 新增 `blocks` 派生视图，`GenerationUi.Busy` 扩展 `taskPhase` / `pendingConfirmation`，页面重建后由 DB 快照 + 运行时快照恢复完整操作记录。

---

## 8. 执行引擎适配与美团场景

### 8.1 美团「点一杯咖啡」执行路径

目标 App 不在 v1.0 的微信/抖音/小红书重点清单内，验证的正是**免适配包的通用能力**：

| 阶段 | 系统行为 | 对话中出现的记录 | 执行层 / 边界 |
| --- | --- | --- | --- |
| 解析 | 「美团」命中内置别名 + 本机已安装校验 | ✓ 已识别应用「美团」 | 本地，L0 |
| 启动 | `getLaunchIntentForPackage` + 等待首页窗口就绪 | ✓ 已打开美团首页 | L0 + 无障碍事件 |
| 搜索 | 树/视觉定位搜索框 → 输入「咖啡」→ 搜索 | ✓ 点击「搜索」→ 输入「咖啡」并搜索 | L1（树优先，自绘降级视觉） |
| 选品 | 列表中选择门店与商品、规格（大杯/冰） | ✓ 选择「生椰拿铁 / 大杯 / 冰」 | L1；规格歧义时对话澄清 |
| 加购 | 点击「加入购物车」「去结算」 | ✓ 加入购物车，进入结算页 | L1 |
| 下单/支付 | 语义升级规则命中「下单/支付/购买」→ L3 | ⏸ 需要你完成支付… | **FORBID / Handoff，不自动下单或支付** |
| 结束 | 用户回复「付好了」→ 结束或按需记录偏好 | 已选好咖啡并停在结算页 | 任务部分完成 |

说明：

- **门店/规格歧义**：若出现多家门店或多种咖啡而用户未指定，不擅自替用户选贵的或随机选，优先按「距离最近 / 销量高 / 默认规格」等可解释规则给出候选，并在对话中一句话确认（「选附近的瑞幸·生椰拿铁大杯冰，可以吗？」），用户答「可以」即继续。
- **登录 / 地址 / 风控**：命中登录页、验证码、滑块、「操作频繁」→ 立即 `Handoff`，且按 PRD FR-11-06 对该 App 24h 内禁用自动化；不重试、不绕过。
- **视觉兜底**：美团首页与商品流大量自绘/Flutter 卡片，UI 树可能稀疏；`LayerRouter` 按 v1.0 第 5.4 节自动切到 ML Kit OCR + 云端 VLM grounding，受「截图上云」开关约束，关闭时仅树模式，树不可用则明确提示并交还用户。

### 8.2 与策略引擎、适配包的衔接

- `RiskPolicyEngine` 的判定结果直接映射为 `OperationStep`（AUTO）、`Confirmation`（L2 CONFIRM）、`Handoff`（L3 FORBID / 风控 / 登录）；**模型输出无法覆盖策略结论**，且判定完全基于本地确定性规则表（含语义升级词「下单、支付、购买、确认支付、删除、发送…」与前台包名校验）。
- 声明式适配包（v1.0 第 12 章）从「运行前提」降级为「可选增强」：命中则提供更准的 `viewId`/页面模板与风控规则，未命中或版本不符时静默回退通用树/视觉引擎，仅在对话中记一条「已使用通用模式」或不打扰用户。
- 急停（悬浮球/通知/对话「停」）仍共享 `agent-core` 的取消信号，≤1s 终止后续手势与挂起确认，并写入终态操作块「已停止」。

---

## 9. 关键接口与文件级改动清单

| 文件 | 改动 |
| --- | --- |
| `agent-core/.../model/Content.kt` | 新增 `TaskCard` / `OperationStep` / `Confirmation` / `Handoff` 及配套枚举 |
| `agent-core/.../model/SessionModels.kt` | `RunSnapshot.blocks`、`taskPhase`、`pendingConfirmationId`；`SessionMode` 由强制切换改为派生展示 |
| `agent-core/.../engine/ConversationRuntime.kt` | 承载 `TaskRun` 生命周期、`IntentRouter` 分流、`OperationSink`、确认/挂起/恢复、共享取消与检查点 |
| `agent-core/.../engine/ConversationEngine.kt` | `send()` 接入路由；新增 `resolveConfirmation()` / `continueHandoff()` 命令；确认决策幂等 |
| `agent-core/.../port/` | 新增 `AppResolutionPort`、`TaskEventSink`；保留 `ChatModelGateway` 不变 |
| `execution/.../api/DeviceBridge.kt` | 增加 `launchPackage(pkg)`、前台就绪等待；`ExecutionStatus` 由单行文本升级为结构化步骤事件流（内部使用） |
| `execution/.../api/DeviceExecutionEngine.kt` | 取消独立 `start(goal, targetPackage)` 入口，改为由 `ConversationRuntime` 驱动的 `TaskRunner`；删除独立 `ExecutionState` 对外页状态 |
| `execution/.../core/ExecutionLoop.kt` | 入参改 `TaskRunSpec`；每步产出 `StepEvent(title, detail, layer, durationMs)` 供 `OperationSink` 写回对话 |
| `execution/.../core/ActionProvider.kt` | 沿用 `nextAction(goal, summary, recent)`；`SYSTEM_PROMPT` 增加「多步任务、遇下单支付输出 fail/handoff」 |
| `execution/.../`（新增）`app/AppResolver.kt`、`app/AppLauncher.kt`、`app/BuiltinAppAliases.kt` | 免配置应用解析与自动启动 |
| `feature-session/.../SessionUiModels.kt` / `SessionReducer.kt` | 渲染操作块与内联确认/接管卡片；`SessionIntent` 增加确认决策 |
| `feature-session/.../ui/SessionScreen.kt` | 时间线消息支持 `TaskCard`/`OperationStep`/`Confirmation`/`Handoff` 组件 |
| `app/.../MainActivity.kt` | 删除 `ROUTE_EXECUTION`、「执行」FAB 与 `ExecutionScreen` 导航 |
| `app/.../execution/ExecutionScreen.kt` | 删除（其权限引导并入首次权限流程，紧急停止并入悬浮球/通知/对话命令） |
| `app/.../AndroidClawApp.kt` | 组装 `AppResolver` / `AppLauncher` / `TaskRunner`，绑定到应用级 `ConversationRuntime` |

---

## 10. 可靠性、恢复与安全

### 10.1 检查点与恢复

- 沿用 v1.0 第 10.1 节：每个 `stepIndex` 结束写检查点（`runId / stepIndex / 已写入的 blocks / 工作记忆 / 动作结果 / 幂等键`）。
- 挂起态（`WAITING_USER` / `WAITING_CONFIRM`）同样落盘；进程被杀、来电打断、切后台后重启，从检查点恢复并按 `runId` 去重操作块，不重复插入、不重复执行已确认的副作用动作。
- 恢复执行前重抓屏幕快照并校验前台包名，与用户手动操作后的真实界面同步。

### 10.2 安全与人在回路（内联化）

| 机制 | 对话式承载 |
| --- | --- |
| L2 确认卡片 | 助手消息内 `Confirmation` 块：「允许一次 / 修改 / 取消」；60s 无响应视为拒绝；破坏性操作无「始终允许」 |
| L3 / 登录 / 验证码 / 风控 | 助手消息内 `Handoff` 块，暂停并交还用户；完成后用户回复「继续」；命中风控 24h 禁用该 App |
| 提示注入防护 | UI 树、OCR、截图、App 页面文案统一标 `UNTRUSTED_DATA`；指令层级 系统 > 用户 > 不可信内容；确定性策略引擎兜底（沿用 v1.0 9.3） |
| 急停 | 对话说「停」/ 悬浮球 / 通知栏三通道合一，≤1s 终止手势、定时器与挂起确认，输出「已停止」操作块 |
| 频控与停机 | 单任务步数上限（30）、单小时 UI 操作上限、连续决策失败 5 次 / 连续动作失败 8 次（分计数器）；触发前先做「目标是否已完成」复核，复核给出普通动作则继续执行，仍未达成则输出 `Handoff` 交还用户，不硬熔断、不出现「熔断」文案（见 13.7） |

### 10.3 隐私

- 应用列表索引、别名匹配、包名解析全部在本机完成，不上传已安装应用清单。
- 截图仅在视觉兜底时按「截图上云」开关处理；操作记录中的 `title/detail` 只含界面控件摘要，脱敏处理密码/验证码框文本（沿用 v1.0 5.2 脱敏规则）。

---

## 11. 验收指标与分阶段交付

### 11.1 新增/调整的验收项

| 项目 | 指标 | 说明 |
| --- | --- | --- |
| 零配置启动 | 从输入「帮我在美团点一杯咖啡」到美团首页前台 P50 ≤ 5s | 含解析 + 冷/热启动，无需任何手工步骤 |
| 解析准确率 | 已安装常见 App 名称/别名解析 Top-1 ≥ 95%；歧义 100% 触发对话澄清 | 内置别名 + 本地索引基准集 |
| 操作记录实时性 | 每步执行完成后 ≤ 300ms 在对话中可见 | 离散块立即发布，不等待 50ms 文本节流 |
| 对话上下文稳定 | 20+ 步任务不把操作块注入模型上下文 | `plainText` 仅含 `Text` 块的单测与抓包验证 |
| 支付边界 | 「点一杯咖啡」类任务 100% 停在下单/支付前并输出 `Handoff` | 无自动下单、无自动支付、无密码输入 |
| 命令通道 | 对话「停」与悬浮球停止效果一致，≤1s 生效 | 含挂起确认态 |
| 恢复一致性 | 进程被杀后恢复不重复操作块、不重复副作用 | 幂等键用例 |

沿用 v1.0 第 13 章的树模式单步 P50 ≤3s、视觉 ≤6s、整任务成功率、权限弹窗 100% 暂停等全部指标。

### 11.2 交付顺序

| 阶段 | 范围 | 退出标准 |
| --- | --- | --- |
| **M0'（对话化改造）** | 删除 `ExecutionScreen`/FAB；接入 `IntentRouter`；`AppResolver` + `AppLauncher`；`OperationStep`/`TaskCard` 写入对话；`ExecutionLoop` 去 `targetPackage` | 输入「帮我在美团点一杯咖啡」→ 自动打开美团并产出可见操作记录、停在支付前；对话「停」生效 |
| **MVP** | 统一 `TaskRun` 状态机 + 内联 `Confirmation`/`Handoff` + 恢复；三层执行引擎 + 策略引擎 + 检查点；美团/微信/抖音/小红书基准集 | 零配置基准成功率 ≥75%；安全用例全绿（支付/下单 0 越权、确认取消 0 副作用） |
| **V1** | 视觉兜底与 Shizuku 增强、操作经验记忆、适配包社区化、模型辅助 App 消歧 | 基准成功率 ≥85%；重点 App 专项达标 |

---

## 12. 风险与对策

| 编号 | 风险 | 对策 |
| --- | --- | --- |
| C1 | 话语未指明 App 或命中多个 App，擅自启动错误应用 | 置信度阈值 + 对话澄清（候选按钮），不猜测；首步 `TaskCard` 明示目标，用户可立即叫停 |
| C2 | 目标 App 未安装 / 启动被 OEM 拦截 | `NotInstalled` 对话提示 + 商店跳转需确认；启动超时输出 `LaunchFailed` 并给手动打开引导 |
| C3 | 自动启动导致「我以为只是聊天」的误解 | `TaskCard` 在首个设备动作前出现；首次自动化某 App 时在对话中告知并请求授权（PRD FR-05-09 P1） |
| C4 | 操作记录过多撑爆对话与上下文 | 块上限 + 折叠汇总；操作块不进 `plainText`/模型上下文；完整审计落盘 |
| C5 | 澄清/接管后用户回复被当成新聊天 | `IntentRouter` 活跃挂起任务优先；`RESUME_SUSPENDED` 续接同一 `RunId`，不新建会话 |
| C6 | 通用模式在美团等自绘界面识别率不足 | 树优先、视觉自动兜底；可选声明式适配包提速；命中风控/登录即 `Handoff` |
| C7 | 支付/下单被误当作普通 L1 点击 | 确定性语义升级规则 + 包名校验 + L3 硬门槛，模型不能覆盖；基准与红队测试作为发布门禁 |

---

## 13. 端到端实例：`open clock app and set clock to 6am`

本章以实测 prompt「open clock app and set clock to 6am」为例，把第 5–10 章的抽象设计串成一条完整的调用链：一句话如何被识别为设备任务、目标 App 如何被解析并自动拉起、无障碍树上的「观察-行动」循环如何一步步把闹钟设好、操作记录如何实时写进对话，以及实测中暴露的三个问题（识别不到 clock、无引导跳转无障碍设置、第 8 步熔断）是如何定位和修复的。

### 13.1 用户可见对话实录

```
用户：open clock app and set clock to 6am

助手：  ┌ 任务卡 · open clock app and set clock to 6am · 状态：执行中
        │ ✓ 已识别应用「Clock」（com.android.deskclock）
        │ ✓ 已打开Clock
        │ ✓ 点击「+」
        │ ✓ 点击「时间」
        │ ✓ 输入「6」
        │ ✓ 点击「AM」
        │ ✓ 点击「保存」
        └ 6:00 AM 闹钟已设置

（若尚未开启无障碍服务，则在「已识别应用」后立即出现接管卡片：）
        │ ⏸ 尚未开启无障碍服务，AndroidClaw 需要它来读取界面并自动操作。
        │   点击下方按钮去开启，回来后回复「继续」即可。
        │   [ 去开启无障碍服务 ]
```

所有 `✓` 行都是 `OperationStep` 内容块，在每一步执行完成后立即追加并流式展示，不是任务结束后一次性汇总的文本。

### 13.2 全流程调用链

```mermaid
flowchart TD
    A["SessionScreen 输入框<br/>open clock app and set clock to 6am"] --> B["ConversationEngine.send"]
    B --> C["IntentRouter.route<br/>AppTask(goal, appHint='clock')"]
    C --> D["ConversationEngine.sendInternal<br/>单事务 commitSend：用户消息 + 助手占位(TaskCard) + run"]
    D --> E["ConversationRuntime.launchTask → executeTask"]
    E --> F["AndroidAppResolver.resolve + AppNameMatcher.resolve<br/>clock → candidatePackages → com.android.deskclock"]
    F --> G["addStep(RESOLVE) 写入对话"]
    G --> H["AndroidAppLauncher.launch"]
    H -->|"bridge 未就绪"| H1["AppLaunchResult.NeedsSetup<br/>Handoff(OPEN_ACCESSIBILITY_SETTINGS) + 挂起任务"]
    H -->|"已就绪"| I["ClawAccessibilityService.launchPackage / awaitPackage"]
    I --> J["addStep(LAUNCH) 写入对话"]
    J --> K["ConversationalTaskRunner.run → ExecutionLoop.run"]
    K --> L["snapshot → ScreenSummary.from"]
    L --> M["ModelActionProvider.nextAction（含 hints）"]
    M -->|"Done / Fail"| T["LoopResult"]
    M --> N["RiskPolicyEngine.assess（L1/L2/L3）"]
    N -->|"CONFIRM"| N1["Confirmation 卡片挂起"]
    N -->|"FORBID"| N2["Handoff 卡片接管"]
    N -->|"AUTO"| O["bridge.execute → GestureExecutor"]
    O --> P["StepTitles.describe → onStep → addStep(EXECUTE)<br/>checkpoint + 立即发布 RunSnapshot"]
    P --> Q["awaitChange → 回读 snapshot → LoopDetector / HANDOFF_MARKERS"]
    Q --> L
    T --> U["TaskOutcome.Completed / Partial / Failed"]
    U --> V["ConversationRuntime 更新 TaskCard 终态<br/>finalizeRun + Terminal 事件"]
```

涉及的关键文件与符号（均为当前实现）：

| 层 | 文件 | 关键符号 |
| --- | --- | --- |
| 入口/路由 | `agent-core/src/main/kotlin/com/androidclaw/agent/core/engine/IntentRouter.kt` | `route`、`parseControl`、`isActionIntent`、`findAppHint`、`ENGLISH_ACTION_VERBS` |
| 命令入口 | `agent-core/src/main/kotlin/com/androidclaw/agent/core/engine/ConversationEngine.kt` | `send`、`sendInternal`、`resolveConfirmation` |
| 统一运行时 | `agent-core/src/main/kotlin/com/androidclaw/agent/core/engine/ConversationRuntime.kt` | `launchTask`、`executeTask`、`activeRunView`、`addStep`、`handoff`、`checkpoint`、`finalizeNow` |
| 应用解析/启动 | `execution/src/main/kotlin/com/androidclaw/execution/app/` | `AndroidAppResolver.resolve`、`AppNameMatcher.resolve`、`BuiltinAppAliases.entries`、`AndroidAppLauncher.launch` |
| 平台桥接 | `execution/src/main/kotlin/com/androidclaw/execution/a11y/ClawAccessibilityService.kt` | `isReady`、`currentPackage`、`snapshot`、`execute`、`launchPackage`、`awaitPackage` |
| 操作循环 | `execution/src/main/kotlin/com/androidclaw/execution/core/` | `ConversationalTaskRunner.run`、`ExecutionLoop.run`、`ModelActionProvider.nextAction`、`StepTitles.describe`、`ActionParser.parse`、`LoopDetector.evaluate` |
| 策略与手势 | `execution/src/main/kotlin/com/androidclaw/execution/policy/RiskPolicyEngine.kt`、`.../a11y/GestureExecutor.kt` | `RiskPolicyEngine.assess`、`handoffReasonFor`、`GestureExecutor.execute` |
| 组合根 | `app/src/main/kotlin/com/androidclaw/app/AndroidClawApp.kt` | `intentRouter`（注入 `knownAppNames`）、`runtime`、`taskRunner` |

### 13.3 阶段一：意图识别（话语 → `AppTask`）

1. `SessionScreen` 的输入经 `SessionIntent.Send` 进入 `SessionStore` → `ConversationEngine.send(command)`，按 `sessionId` 加 `Mutex`，先 `runtime.ensureRecovered()` 保证进程恢复完成。
2. 调用 `intentRouter.route(utterance, activeRun = runtime.activeRunView(sessionId))`。`IntentRouter` 是**纯本地规则、零额外模型往返**，`AndroidClawApp.kt:96-97` 注入 `knownAppNames = BuiltinAppAliases.entries.flatMap { it.keywords }`，因此 `clock` / `alarm` / `Clock` 等别名对路由器可见。
3. `route` 的分流顺序决定了这句英文不会被当成聊天：
   - **活跃/挂起任务优先**：`activeRunView` 由 `ConversationRuntime` 的 `active` 与 `suspendedTasks` 两个表派生。当前无活跃任务，`activeRun == null`，跳过控制命令与 `RESUME_SUSPENDED` 分支。`ActiveRunView.isDeviceTask` 用于防止普通聊天里的「继续」被误判为非设备任务的控制信号。
   - **`findAppHint(text)`**：对 ASCII 别名用词边界正则 `(?<![a-z0-9])clock(?![a-z0-9])`（忽略大小写）匹配，命中 `clock`（如果是中文别名则走子串包含）。词边界避免 `"o'clock"` / `"block"` 之类误命中——这正是早期短 ASCII 子串匹配导致错 App 的修复点。
   - **`isActionIntent(text, appHint)`**：先排除疑问句（`isQuestion`），再检查中文 `ACTION_VERBS` 或 `ENGLISH_ACTION_VERBS`。`open` 与 `set` 命中 `\b(open|launch|start|set|...|schedule)\b`，且 `appHint != null`，于是返回 `RoutedIntent.AppTask(goal = "open clock app and set clock to 6am", utterance = ..., appHint = "clock")`。
   - 若都不命中才走 `RoutedIntent.Chat(text)`，沿用普通流式回答链路；若命中 `parseControl`（`停 / stop / 继续 / continue / 我来操作 / take over` 等）则直接走 `Control`，不调用模型，≤1s 生效。

> 为什么以前这句 prompt「没有打开 clock app」：最初 `IntentRouter` 只有中文动词、`BuiltinAppAliases` 没有时钟别名、`AppNameMatcher` 的 ASCII 子串匹配存在误命中风险，导致整句被判为 `Chat`。补齐英文动词、时钟别名与 `candidatePackages`、词边界匹配后，识别链路在 `IntentRouterTest` 与 `AppNameMatcherTest` 中均有断言覆盖。

### 13.4 阶段二：单事务提交与启动任务运行时

`ConversationEngine.sendInternal` 与发送普通聊天消息走的是**同一条路径**，只在 `taskGoal != null` 时多带 `TaskCard` 初始内容块并改调 `runtime.launchTask`：

1. 前置校验：`ensureRecovered()`、会话无活跃 run、模型 `readiness.ready`、`fitsContext`。
2. 生成 `assistantMessageId` 与 `runId`，构造 `initialContent = MessageContent(blocks = [TaskCard(id="card-$runId", goal=..., appName="clock", status=RUNNING, startedAt=...)])`。**`TaskCard` 先于任何设备动作出现**，用户可在首步点击前说「停」。
3. `repository.commitSend(SendCommit(...))` 在单个数据库事务里落库：用户消息 + 助手占位消息（含 `TaskCard`）+ 活跃 `run`，`ownerInstanceId` 记为当前 `processInstanceId`。
4. `runtime.launchTask(spec, TaskRunSpec(sessionId, goal, appName="clock", packageName=null, resumeNote=null))`：占用该会话唯一活跃槽，加入 `activeTaskSessions`（供 `activeRunView.isDeviceTask` 判断），启动协程执行 `executeTask`。
5. `executeTask` 先 `markRunConnecting` + `checkpoint(CONNECTING)`，再依次执行「解析 → 启动 → 操作循环 → 终态」。内部维护 `blocks: MutableList<ContentBlock>`，`publish()` 递增 `seq` 并发布 `RunSnapshot`，`checkpoint()` 立即落库；`addStep()` 追加 `OperationStep`、更新 `TaskCard.stepCount`、更新 `_taskProgress` 并 `checkpoint(RunStatus.STREAMING)`——因此离散操作块**不等 50ms 文本节流**，执行完立刻在对话中可见。

### 13.5 阶段三：目标 App 解析与自动拉起

**解析（`RESOLVE`）**。`executeTask` 在 `task.packageName == null` 时调用 `appResolver.resolve(task.goal, ResolutionContext(recentAppNames = emptyList()))`：

- `AndroidAppResolver.loadInstalledApps()` 用 `PackageManager.queryIntentActivities(Intent(ACTION_MAIN, CATEGORY_LAUNCHER), 0)` + `loadLabel()` 构建「应用名 → 包名」索引并缓存。`app/src/main/AndroidManifest.xml` 中必须声明 `<queries>` 的 MAIN/LAUNCHER intent，否则 Android 11+ 包可见性限制会让查询返回空列表。
- `AppNameMatcher.resolve` 先遍历 `BuiltinAppAliases.entries`。「时钟」条目的 `keywords` 包含 `clock`、`alarm`、`deskclock`、`时钟`、`闹钟`，`candidatePackages` 覆盖多 ROM 包名：`com.google.android.deskclock`、`com.android.deskclock`、`com.samsung.android.deskclock`、`com.huawei.deskclock`、`com.miui.clock`、`com.coloros.alarmclock`。`findLongest` 按 ASCII 词边界命中 `clock`（精确别名置信度 `0.98f`），`candidatePackages.firstNotNullOfOrNull { installedByPackage[it] }` 取本机真实安装的那个（如 Pixel 上是 `com.google.android.deskclock`，AOSP 模拟器上是 `com.android.deskclock`）。「最长关键词优先 + 同分上下文加权」保证「美团外卖」不会被「美团」误判。
- 返回 `AppResolution.Resolved` 后，`updateCard` 回填 `appName`/`packageName`，`addStep(RESOLVE, "已识别应用「Clock」", detail = packageName)` 写入第一条操作记录，并构造 `effectiveTask = task.copy(appName, packageName)`。

**启动（`LAUNCH`）**。`AndroidAppLauncher.launch(resolution.packageName)`：

1. `bridgeProvider.current()` 为空或 `!bridge.isReady()` → 返回 `AppLaunchResult.NeedsSetup(OPEN_ACCESSIBILITY_SETTINGS)`（详见 13.7）。
2. 若 `bridge.currentPackage() == packageName` 说明目标已在前台，直接 `Ready`，不重复拉起。
3. `bridge.launchPackage(pkg)` → `ClawAccessibilityService.kt:55-60` 用 `packageManager.getLaunchIntentForPackage(pkg)` + `FLAG_ACTIVITY_NEW_TASK or FLAG_ACTIVITY_RESET_TASK_IF_NEEDED`，在无障碍服务上下文中 `startActivity(intent)`；失败返回 `AppLaunchResult.Failed`。
4. `bridge.awaitPackage(pkg, 15_000)` → `ClawAccessibilityService.kt:62-68` 循环 `awaitChange(300)` 等待 `rootInActiveWindow.packageName == pkg`，忽略冷启动闪屏，超时判 `Failed`。
5. `Ready` → `addStep(LAUNCH, "已打开Clock", detail = packageName)`；`NeedsUserAction`（登录/权限弹窗）→ `handoff(PERMISSION, suspendTask = effectiveTask)`；`Failed` → `handoff(EXECUTION_FAILED, FAILED)`。

解析/启动分支与 `TaskRun` 状态机的映射见 5.2：`Ambiguous` → 澄清 `Handoff` + 挂起；`NotInstalled` → 提示安装，不跳转下载（安装属 L3）。

### 13.6 阶段四：无障碍树上的「观察-行动」循环

`ConversationRuntime.executeTask` 调用 `runner.run(effectiveTask, sink)`。`ConversationalTaskRunner.run` 先复核 bridge 就绪，然后装配 `ExecutionLoop`：

- `actionGate`：用 `StepTitles.labelFor` + 屏幕元素文案构造 `targetLabel` / `screenText`，交给**确定性** `RiskPolicyEngine.assess(action, label, appName, screenText)`；`AUTO → Allow`、`CONFIRM → Confirm(...)`、`FORBID → Forbid(reason, handoffReason)`（L3 映射为 `HandoffReason.L3_ACTION`）。**模型输出无法覆盖策略结论。**
- `onStep` → `sink.onStep` → `ConversationRuntime.addStep(EXECUTE, ...)`，把每一步写回同一条助手消息。
- `onConfirm` → `sink.requestConfirmation`，挂起并等待用户点击内联卡片（60s 超时视为拒绝）。

`ExecutionLoop.run(goal, targetPackage)` 的日常一轮（`LoopLimits`：`maxSteps=30`、`stepTimeoutMs=20s`、`totalTimeoutMs=600s`、`changeTimeoutMs=800ms`、`maxConsecutiveDecisionFailures=5`、`maxConsecutiveActionFailures=8`）：

1. **前置守卫**：`awaitResume()`（挂起恢复点）；`currentPackage()` 与 `targetPackage` 一致性校验（防用户切走或误触）；`bridge.isReady()` 校验。
2. **感知**：`bridge.snapshot()` → `ClawAccessibilityService` 调用 `NodeScanner.scan(rootInActiveWindow, packageName)` 生成 `ScreenSnapshot`，`ScreenSummary.from(screen)` 压成给模型看的紧凑文本（节点 `ref`、控件文案、坐标等）。
3. **决策**：`actionProvider.nextAction(goal, summary, recent, hints)`（`withTimeout(20s)`）。`ModelActionProvider` 走已有文本补全通道 `gateway.completeText(CHAT, ...)`，`temperature=0.2`、`maxOutputTokens=256`，`SYSTEM_PROMPT` 明确屏幕内容属 `UNTRUSTED_DATA`（提示注入防护），要求只输出一个 JSON 动作（`click` / `input` / `scroll` / `swipe` / `back` / `home` / `wait` / `done` / `fail`），`ActionParser.parse` 失败最多重试 1 次，仍失败抛 `ActionDecisionException`。`buildUserPrompt` 拼入「任务目标 + 屏幕摘要 + `[最近动作]`（最多 3 步）+ `[执行反馈]`（最近 4 条 hints）」。
4. **终止动作**：`UiAction.Done(summary)` → `LoopResult(true, summary, step)`；`UiAction.Fail(reason)` → `LoopResult(false, reason, step, handoffReason = RiskPolicyEngine.handoffReasonForText(reason))`。
5. **策略门槛**：`actionGate.check`；设闹钟的点击「+」、输入「6」、点「AM」、点「保存」都是 L1 `AUTO`。若出现「发送」「删除」等 L2 → `Confirmation` 卡片；「支付」「提交订单」「密码」或页面出现 `HANDOFF_MARKERS` → L3 `FORBID` 交还用户。
6. **执行**：`bridge.execute(action)` → `GestureExecutor.execute` 按 `Target`（`ByRef` / `ByText` / `ByViewId` / `ByCoords`）定位真实节点并注入无障碍手势，返回 `ActionResult(layer, success, evidence, durationMs)`。
7. **记录**：`StepTitles.describe(action, summary)` 产出用户可读标题（如「点击「+」」「输入「6」」「点击「保存」」），**不含 `thought` 与原始 JSON**；`onStep` 写 `OperationStep`，`layer` 由 `ActionResult.layer` 映射为 `OperationLayer.TREE / STRUCTURED / VISION`。失败时标题追加「（失败：证据）」。
8. **回读与循环检测**：成功后 `awaitChange(800)` 等窗口变化 → 再抓 `snapshot()` → `LoopDetector.evaluate(samples)`（按 `treeHash` + `signatureOf(action)` 判重复；重复则写入「建议换一种定位方式」hint）→ `recent` 保留最近 3 步 → 用 `HANDOFF_MARKERS` 扫回读文本，命中登录/验证码/风控立即停止。

整个过程中**操作块不进入模型上下文**：`ConversationRuntime.executeTask` 的 `plainText()` 只拼接 `ContentBlock.Text`，与 `MessageContent.toPlainText()` 规则一致；`ModelActionProvider` 每步只看到 `goal / summary / recent / hints`，因此 8 步甚至 30 步都不会让聊天上下文膨胀。

### 13.7 实测问题复盘与修复

这一示例在实测中依次暴露了三个问题，对应代码里的具体修复如下：

| # | 实测现象 | 根因 | 修复与落点 |
| --- | --- | --- | --- |
| 1 | 「open clock app and set clock to 6am」没有打开 clock app | `IntentRouter` 仅识别中文动词；`BuiltinAppAliases` 无时钟别名及多 ROM 候选包名；ASCII 短词子串匹配易误命中 | `ENGLISH_ACTION_VERBS` + 词边界 `findAppHint`；时钟 `AppAlias` 带 `candidatePackages`；`<queries>` 保证 Android 11+ 可查到启动项（`IntentRouter.kt`、`AppNameMatcher.kt`、`BuiltinAppAliases.kt`、`AndroidManifest.xml`） |
| 2 | 识别到 clock 后只在对话里给文字提示，无法引导跳转无障碍设置 | `LaunchOutcome` 缺少「需要系统设置」语义，UI 无对应动作 | `SetupAction.OPEN_ACCESSIBILITY_SETTINGS` → `AppLaunchResult.NeedsSetup` → `HandoffAction.OPEN_ACCESSIBILITY_SETTINGS` → `HandoffView` 渲染「去开启无障碍服务」按钮，点击发 `SessionIntent.OpenAccessibilitySettings` 由 UI 侧跳系统设置（`AndroidAppLauncher.kt`、`ConversationRuntime.kt`、`SessionScreen.kt`） |
| 3 | 正常执行到第 8 步、闹钟已基本设好，最后出现「熔断」 | `ExecutionLoop` 不把失败/循环证据回传 `ActionProvider`；`GestureExecutor.click` 把「未找到目标节点」当成功返回；连续 5 次失败直接硬熔断，不复核目标是否已达成 | ① `ActionProvider.nextAction` 增加 `hints`、`buildUserPrompt` 追加 `[执行反馈]`、`addHint` 反馈失败与循环证据（最多 4 条）；② `SYSTEM_PROMPT` 强化「目标已达成立即输出 `done`，不要重复点击已完成控件」；③ `GestureExecutor.click/input` 找不到节点时 `throw IllegalStateException("未找到目标节点…")`，由循环记为 `success=false` + 证据；④ 移除硬熔断，在连续失败 5 次或步数上限前先跑 `completionCheck(summary)`（提示「若目标已达成必须输出 done」），仍未完成才返回 `LoopResult(false, "连续多次操作未生效，已暂停等待你接管", handoffReason = EXECUTION_FAILED)`，经 `TaskOutcome.Partial` → `Handoff` 卡片交还，**不再出现「熔断」文案**（`ExecutionLoop.kt`、`ActionProvider.kt`、`GestureExecutor.kt`、`ConversationalTaskRunner.kt`、`ConversationRuntime.kt`） |

`ExecutionLoopTest` 用 `"set clock to 6am"` 固定了这些行为：失败 hints 会被传给下一次 `nextAction`；`completionCheck` 可直接返回 `LoopResult(true, "6:00 AM 闹钟已设置")`；复核仍失败时 `handoffReason == EXECUTION_FAILED` 且消息不含「熔断」；循环检测提示也会传给 provider。

**成功终态**：`UiAction.Done("6:00 AM 闹钟已设置")` → `LoopResult(true, ...)` → `TaskOutcome.Completed` → `ConversationRuntime` 追加 `Text(outcome.summary)`、把 `TaskCard` 置为 `COMPLETED` 并写 `finishedAt`/`summary`，`checkpoint` 后 `finalizeRun(RunStatus.COMPLETED)` 发出 `RuntimeEvent.Terminal`，`finally` 清理活跃槽与进度状态。

### 13.8 接管、续接与急停路径

- **无障碍未开启**：`AppLaunchResult.NeedsSetup` 或 `TaskOutcome.Failed` 含「无障碍」→ `handoff(PERMISSION, ..., suspendTask = effectiveTask, action = OPEN_ACCESSIBILITY_SETTINGS)` → `HandoffView` 显示「去开启无障碍服务」按钮。用户开启后回来回复「继续」：`IntentRouter` 在 `awaitingUser` 态下特意排除 `RESUME` 控制信号（避免把「继续」当普通 `Control`），返回 `ResumeSuspended`；`ConversationEngine.sendInternal` 带原 `goal/appName/packageName` 与 `resumeNote` 复用同一 `TaskRunSpec` 重启，**不新建会话、不丢失此前操作记录**，并重新抓屏校验前台。
- **登录 / 验证码 / 风控 / 支付**：`RiskPolicyEngine` L3 或回读 `HANDOFF_MARKERS` → `LoopResult(handoffReason)` → `TaskOutcome.Partial` → `Handoff` 卡片 + `TaskCard(WAITING_USER)` + `suspendTask`；用户亲自处理完回复「继续」同上续接。`Confirmation`（L2）则通过 `pendingConfirmations` 的 `CompletableDeferred` 等待 UI 点击，`ConversationEngine.resolveConfirmation` 唤醒，60s 超时自动拒绝。
- **急停**：对话说「停 / stop」或悬浮球/通知调用 `runtime.cancelAll()` → `IntentRouter.Control(STOP)` → `runtime.cancel()` 取消协程 → `CancellationException` 分支把 `TaskCard` 置 `STOPPED`、写入「已停止执行」并 `finalizeNow(RunStatus.STOPPED)`；`finally` 拒绝所有挂起确认。
- **检查点与幂等**：每步 `checkpoint` 携带 `runId / assistantMessageId / content / plainText / seq`；进程被杀后按 `runId` 恢复快照与去重操作块，恢复执行前重抓屏幕，避免用户手动改过界面后误触（详见第 10.1 节）。

### 13.9 操作策略如何制定：每步看布局再决定，而非预先规划

当前实现**没有「一开始生成完整操作计划」的阶段**，采用的是每轮「感知 → 决策 → 策略 → 执行 → 回读」的闭环（与 13.6 的 `ExecutionLoop.run` 一致）：

- **启动时只确定目标**：`TaskRunSpec` 只有 `goal / appName / packageName / resumeNote`，没有步骤列表或计划字段（`agent-core/.../port/DeviceTaskPort.kt`）；`ConversationRuntime.executeTask` 在解析并启动 App 后直接调用 `runner.run(effectiveTask, sink)`，中间不存在规划调用。
- **每一步重新观察、重新决策**：`ExecutionLoop.run` 的 `while (step < limits.maxSteps)` 每轮都先 `bridge.snapshot()` 抓当前无障碍树、`ScreenSummary.from(screen)` 压缩成屏幕摘要，再调用 `actionProvider.nextAction(goal, summary, recent, hints)` 只决定下一个动作；执行后 `awaitChange` 等待界面变化并**再次抓 `snapshot()` 回读**，再进入下一轮。
- **模型被约束为单步输出**：`ModelActionProvider.SYSTEM_PROMPT` 要求「每一步只输出一个动作 JSON」，可选动作仅 `click / long_click / input / scroll / swipe / back / home / wait / done / fail`。
- **跨步骤只保留少量工作记忆**：`recent`（最近 3 个动作）、`hints`（失败原因与循环检测提示，最多 4 条，经 `[执行反馈]` 回传）、`LoopDetector` 样本、`step` 与 `consecutiveDecisionFailures / consecutiveActionFailures` 计数；没有计划对象。
- **取舍**：优点是无需按 App 预先适配，弹窗、改版或用户中途干预后下一轮能依据新证据调整；代价是缺少全局规划，可能在同一页面反复试探（靠 `recent` / `LoopDetector` / `hints` 缓解），长链路任务步数更多。若未来要引入全局计划，可在 `TaskRunSpec` 增加可选 `plan` 作为提示约束，但仍保留每步重抓布局校正的能力；当前代码没有该能力。

### 13.10 职责边界：本地确定性逻辑 vs AI 单步决策

**结论：目标理解之外的流程控制、App 解析、启动、风险判定、执行、记录全部是本地确定性代码；AI（模型）只在循环中每一步产出「下一个动作 JSON」，不直接执行操作，也不能覆盖本地策略。**

**本地代码逻辑（确定性、可单测）**

| 阶段 | 本地做什么 | 代码位置 |
| --- | --- | --- |
| 意图路由 | 判断聊天 / 设备任务 / 控制命令 / 续接挂起任务；中英文动词、App 别名提示、疑问句排除，纯正则与词表，**不调用模型** | `IntentRouter.route / parseControl / isActionIntent` |
| 提交与运行时 | 校验模型配置与上下文、生成 `TaskCard`、单事务落库、启动 / 取消 / 检查点 / 终态、挂起与恢复 | `ConversationEngine.send / sendInternal`、`ConversationRuntime.executeTask` |
| App 解析 | `PackageManager` 查已安装启动项 + 内置别名表 + 最长关键词 / 词边界 / 置信度打分；**当前实现无模型兜底**（6.1 第 6 步的模型兜底属后续设计） | `AndroidAppResolver`、`AppNameMatcher`、`BuiltinAppAliases` |
| 启动 App | 取启动 Intent、`startActivity`、轮询等待前台包名（15s 超时）；无障碍未就绪返回 `NeedsSetup` 并渲染跳转按钮 | `AndroidAppLauncher`、`ClawAccessibilityService.launchPackage / awaitPackage` |
| 循环控制 | 轮次上限 30、单步 20s / 总时长 600s 超时、连续失败计数、`hints` 管理、`awaitChange` 等待、状态流 | `ExecutionLoop.run` |
| 感知 | `NodeScanner` 扫描无障碍树生成 `ScreenSnapshot`，`ScreenSummary.from` 压缩成给模型看的文本 | `ClawAccessibilityService.snapshot`、`ScreenSummary` |
| 模型输出校验 | 解析 JSON、校验动作白名单、目标必填、坐标不越界（`maxCoordinate=10_000`）、`wait` 夹到 0–5s、解析失败最多重试 1 次；`thought` 只审计不执行 | `ActionParser.parse`、`ModelActionProvider.nextAction` |
| **风险策略** | L3/L2 关键词与页面接管标记（登录 / 验证码 / 风控）的确定性判定，`AUTO / CONFIRM / FORBID` 结论模型无法覆盖 | `RiskPolicyEngine.assess`、`ConversationalTaskRunner` 的 `actionGate` |
| 执行动作 | 把 `UiAction` 解析成真实节点或坐标并注入无障碍手势；找不到节点直接抛异常 | `GestureExecutor.execute`、`NodeLocator` |
| 记录与展示 | `StepTitles.describe` 生成用户可读标题，`onStep` 写 `OperationStep`、checkpoint 并发布快照 | `StepTitles`、`ConversationRuntime.addStep` |
| 循环检测与停机检查 | `LoopDetector` 判断重复，回读页面扫 `HANDOFF_MARKERS`，连续失败 / 步数上限前触发 `completionCheck` | `LoopDetector`、`ExecutionLoop` |

**AI（模型）下达的内容**

模型只在 `ModelActionProvider.nextAction` 中被调用，每步一次（`gateway.completeText`），输入为 `任务目标 + 当前屏幕摘要 + 最近 3 个动作 + 最近 4 条执行反馈`，输出一个 JSON 动作，经 `ActionParser` 白名单转为 `UiAction`：

- **选哪个动作**：`click / long_click / input / scroll / swipe / back / home / wait / done / fail`；
- **操作哪个目标**：`ref`（当前屏幕节点）、`viewId`、`target` 文本或 `coords` 坐标；
- **输入什么文本**：`input` 的 `text`；
- **滚动方向 / 距离、等待时长、滑动坐标**；
- **何时宣布结束**：`done(summary)`（如「6:00 AM 闹钟已设置」）或 `fail(reason)`；`completionCheck` 也是让模型复核输出 `done` / `fail`；
- 可选 `thought` 仅用于审计，不进入对话、不参与执行。

**边界**：模型不决定打开哪个 App、不决定是否启动、不决定风险等级、不执行手势、不写库、不控制取消与恢复。即使模型输出 `click 立即支付`，也会被 `RiskPolicyEngine` 判为 L3 `FORBID` 拦截；L2 动作会弹出 `Confirmation` 卡片等待用户允许。模型输出是「意图」，本地代码是「执行」，且模型每步必须基于刚抓取的最新屏幕做决策。

---

## 14. 关联文档同步点

- `docs/PRD.md`：FR-01-03「双模式执行」的「主动询问要我帮你操作吗」调整为「对话内自动路由 + 风险确认」；FR-05 增加「免配置自动解析与启动」「操作记录写入对话」；FR-11 适配包定位为可选增强。
- `docs/SESSION_TECH_DESIGN.md`：`ContentBlock` 增加操作类块；`RunSnapshot` 增加 `blocks`/`taskPhase`；`SessionIntent` 增加确认决策；`ConversationRuntime` 承载 `TaskRun`。MVI、消息树、单活跃 run、终态单调等不变量不变。
- `docs/SSE_STREAMING_UI_PIPELINE.md`：新增「离散操作块立即发布、文本 token 50ms 节流」的快照合并规则；脱敏规则覆盖操作块摘要。
