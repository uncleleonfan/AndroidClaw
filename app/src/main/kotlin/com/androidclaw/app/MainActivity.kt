package com.androidclaw.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Surface
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.androidclaw.agent.core.model.SessionId
import com.androidclaw.app.execution.ExecutionScreen
import com.androidclaw.app.settings.ModelSettingsScreen
import com.androidclaw.app.ui.theme.AndroidClawTheme
import com.androidclaw.feature.session.SessionListViewModel
import com.androidclaw.feature.session.SessionStore
import com.androidclaw.feature.session.SessionViewModel
import com.androidclaw.feature.session.list.SessionListStore
import com.androidclaw.feature.session.ui.SessionDrawerRoute
import com.androidclaw.feature.session.ui.SessionRoute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as AndroidClawApp).container
        setContent {
            AppNavHost(container = container)
        }
    }
}

@Composable
fun AppNavHost(container: AppContainer) {
    AndroidClawTheme {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            AppNavContent(container)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppNavContent(container: AppContainer) {
    val navController = rememberNavController()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val showExecutionFab = backStackEntry?.destination?.route == ROUTE_CHAT
    val listFactory = remember(container) { sessionListViewModelFactory(container) }
    val listViewModel: SessionListViewModel = viewModel(factory = listFactory)

    var currentSessionId by rememberSaveable {
        mutableStateOf<String>(container.idGenerator.newId())
    }

    val closeDrawer: () -> Unit = {
        scope.launch { drawerState.close() }
    }
    val openDrawer: () -> Unit = {
        scope.launch { drawerState.open() }
    }
    val startNewSession: () -> Unit = {
        currentSessionId = container.idGenerator.newId()
        closeDrawer()
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet {
                SessionDrawerRoute(
                    viewModel = listViewModel,
                    currentSessionId = SessionId(currentSessionId),
                    onSessionSelected = { id ->
                        currentSessionId = id.value
                        closeDrawer()
                    },
                    onNewSession = startNewSession,
                    onOpenSettings = {
                        closeDrawer()
                        navController.navigate(ROUTE_SETTINGS)
                    },
                    onSessionRemoved = { id ->
                        if (id.value == currentSessionId) startNewSession()
                    },
                    onCloseDrawer = closeDrawer,
                )
            }
        },
    ) {
        Box(Modifier.fillMaxSize()) {
            NavHost(
                navController = navController,
                startDestination = ROUTE_CHAT,
            ) {
            composable(ROUTE_CHAT) {
                val sessionId = SessionId(currentSessionId)
                val sessionViewModel = remember(sessionId) {
                    sessionViewModelFactory(container, sessionId).create(
                        SessionViewModel::class.java,
                        CreationExtras.Empty,
                    )
                }
                DisposableEffect(sessionViewModel) {
                    onDispose { sessionViewModel.close() }
                }
                SessionRoute(
                    viewModel = sessionViewModel,
                    onOpenDrawer = openDrawer,
                    onOpenModelSettings = { navController.navigate(ROUTE_SETTINGS) },
                    onSessionRemoved = startNewSession,
                )
            }
            composable(ROUTE_SETTINGS) {
                ModelSettingsScreen(
                    store = container.modelConfigStore,
                    onBack = { navController.popBackStack() },
                )
            }
            composable(ROUTE_EXECUTION) {
                ExecutionScreen(
                    container = container,
                    onBack = { navController.popBackStack() },
                )
            }
            }
            if (showExecutionFab) {
                FloatingActionButton(
                    onClick = { navController.navigate(ROUTE_EXECUTION) },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(16.dp),
                ) {
                    Text("执行")
                }
            }
        }
    }
}

private const val ROUTE_CHAT = "chat"
private const val ROUTE_SETTINGS = "settings"
private const val ROUTE_EXECUTION = "execution"

private fun pageScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

private fun sessionListViewModelFactory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
    initializer {
        SessionListViewModel(
            SessionListStore(
                repository = container.sessionRepository,
                engine = container.engine,
                commandExecutor = container.commandExecutor,
                clock = container.clock,
                idGenerator = container.idGenerator,
                scope = pageScope(),
            ),
        )
    }
}

private fun sessionViewModelFactory(
    container: AppContainer,
    sessionId: SessionId,
): ViewModelProvider.Factory = viewModelFactory {
    initializer {
        SessionViewModel(
            SessionStore(
                sessionId = sessionId,
                repository = container.sessionRepository,
                engine = container.engine,
                runtime = container.runtime,
                gateway = container.gateway,
                modelConfigStore = container.modelConfigStore,
                commandExecutor = container.commandExecutor,
                clock = container.clock,
                idGenerator = container.idGenerator,
                scope = pageScope(),
            ),
        )
    }
}
