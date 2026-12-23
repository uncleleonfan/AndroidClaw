# AndroidClaw

装在用户自己手机上的开源私人 AI 助理 —— 支持流式对话、多会话管理、长短期记忆，以及基于无障碍服务的设备操作能力。全部模型推理通过用户自行配置的云端模型服务完成，数据本地优先。

## 模块

| 模块 | 说明 |
| --- | --- |
| `app` | Android 应用入口、主界面与设置 |
| `agent-core` | 对话引擎、上下文装配、会话命令与领域模型 |
| `core-data` | Room 持久化、SharedPreferences 配置与密钥存储 |
| `providers` | OpenAI 兼容协议网关、SSE 流式解析与错误归类 |
| `feature-session` | 会话状态管理、会话列表与聊天 UI |
| `execution` | 无障碍服务、动作解析、执行循环与悬浮球 |
| `docs` | PRD 与技术设计文档 |

## 构建

需要 JDK 17+ 与 Android SDK，在 `local.properties` 中配置 `sdk.dir`：

```bash
./gradlew assembleDebug
./gradlew test
```

安装后可在设置中配置模型服务商（内置豆包 / DeepSeek 预设及通用 OpenAI 兼容协议）与自己的 API Key。项目不包含任何内置密钥。

## 许可证

[Apache-2.0](LICENSE)
