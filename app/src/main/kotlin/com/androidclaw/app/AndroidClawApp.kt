package com.androidclaw.app

import android.app.Application
import android.content.Context
import com.androidclaw.agent.core.engine.ContextAssembler
import com.androidclaw.agent.core.engine.ConversationEngine
import com.androidclaw.agent.core.engine.ConversationRuntime
import com.androidclaw.agent.core.engine.RuntimeLimits
import com.androidclaw.agent.core.engine.SessionCommandExecutor
import com.androidclaw.agent.core.engine.TitleService
import com.androidclaw.agent.core.model.Clock
import com.androidclaw.agent.core.model.IdGenerator
import com.androidclaw.agent.core.model.SystemClock
import com.androidclaw.agent.core.model.SystemIdGenerator
import com.androidclaw.agent.core.port.ChatModelGateway
import com.androidclaw.agent.core.port.ModelConfigStore
import com.androidclaw.agent.core.port.SessionRepository
import com.androidclaw.core.data.db.ClawDatabase
import com.androidclaw.core.data.db.ClawDatabaseFactory
import com.androidclaw.core.data.repository.RoomSessionRepository
import com.androidclaw.core.data.repository.SharedPrefsModelConfigStore
import com.androidclaw.core.data.security.AndroidKeystoreSecureStore
import com.androidclaw.core.data.security.SecureStore
import com.androidclaw.providers.OpenAiCompatibleGateway
import com.androidclaw.execution.a11y.ClawAccessibilityService
import com.androidclaw.execution.api.DeviceBridgeProvider
import com.androidclaw.execution.api.DeviceExecutionEngine
import com.androidclaw.execution.core.ModelActionProvider
import com.androidclaw.execution.overlay.ExecutionForegroundService
import com.androidclaw.execution.overlay.FloatingBallController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class AndroidClawApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.warmUp()
    }
}

/**
 * 手工依赖容器：应用级单例（运行时、引擎、仓库、命令队列）生命周期与进程一致，
 * 页面级 Store 的协程作用域由各 ViewModel 创建并在销毁时取消。
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    init {
        ExecutionForegroundService.engineProvider = { deviceExecutionEngine }
    }

    val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val clock: Clock = SystemClock
    val idGenerator: IdGenerator = SystemIdGenerator

    val secureStore: SecureStore by lazy { AndroidKeystoreSecureStore(appContext) }
    val database: ClawDatabase by lazy { ClawDatabaseFactory.create(appContext, secureStore) }
    val sessionRepository: SessionRepository by lazy { RoomSessionRepository(database) }
    val modelConfigStore: ModelConfigStore by lazy { SharedPrefsModelConfigStore(appContext, secureStore) }
    val gateway: ChatModelGateway by lazy { OpenAiCompatibleGateway(modelConfigStore) }
    val contextAssembler: ContextAssembler by lazy { ContextAssembler() }

    val runtime: ConversationRuntime by lazy {
        ConversationRuntime(
            gateway = gateway,
            repository = sessionRepository,
            assembler = contextAssembler,
            clock = clock,
            scope = applicationScope,
            limits = RuntimeLimits(),
            terminalHook = TitleService(sessionRepository, gateway, clock),
        )
    }

    val engine: ConversationEngine by lazy {
        ConversationEngine(
            repository = sessionRepository,
            runtime = runtime,
            gateway = gateway,
            assembler = contextAssembler,
            idGenerator = idGenerator,
            clock = clock,
        )
    }

    val commandExecutor: SessionCommandExecutor by lazy { SessionCommandExecutor(applicationScope) }

    val deviceExecutionEngine: DeviceExecutionEngine by lazy {
        DeviceExecutionEngine(
            bridgeProvider = DeviceBridgeProvider { ClawAccessibilityService.instance },
            actionProvider = ModelActionProvider(gateway),
            clock = clock,
            scope = applicationScope,
        )
    }

    val floatingBall: FloatingBallController by lazy {
        FloatingBallController(appContext, deviceExecutionEngine)
    }

    /** 后台预热数据库与密钥、执行进程中断恢复；失败不影响后续页面按需重试。 */
    fun warmUp() {
        applicationScope.launch(Dispatchers.IO) {
            runCatching {
                runtime.ensureRecovered()
                modelConfigStore.getConfigView()
            }
        }
    }
}
