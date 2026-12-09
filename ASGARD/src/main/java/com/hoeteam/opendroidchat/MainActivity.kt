/*
OpenDroidChat
Copyright (C) 2025-2026 HOE Team. All rights reserved.
The source code is open-sourced under the MIT License.
*/
package com.hoeteam.opendroidchat

import android.app.Activity
import android.content.Context
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.metrics.performance.JankStats
import com.hoeteam.opendroidchat.performance.ChatPerformanceDiagnostics
import kotlinx.coroutines.launch
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import androidx.navigation.NavDestination
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import androidx.navigation.NavType
import com.hoeteam.opendroidchat.data.ConversationHistoryState
import com.hoeteam.opendroidchat.data.SettingsRepository
import com.hoeteam.opendroidchat.data.UpdateManager
import com.hoeteam.opendroidchat.data.dataStore
import com.hoeteam.opendroidchat.network.LlmApiService
import com.hoeteam.opendroidchat.network.UpdateCheckResult
import com.hoeteam.opendroidchat.network.VersionType
import com.hoeteam.opendroidchat.ui.components.ConversationDrawerContent
import com.hoeteam.opendroidchat.ui.components.appWindowInsets
import com.hoeteam.opendroidchat.ui.components.collectConversationHistory
import com.hoeteam.opendroidchat.ui.components.LegalConsentDialog
import com.hoeteam.opendroidchat.ui.screens.ChatScreen
import com.hoeteam.opendroidchat.ui.screens.ModelEditScreen
import com.hoeteam.opendroidchat.ui.screens.ModelSettingsScreen
import com.hoeteam.opendroidchat.ui.screens.SettingsScreen
import com.hoeteam.opendroidchat.ui.screens.McpScreen
import com.hoeteam.opendroidchat.ui.screens.McpServerEditScreen
import com.hoeteam.opendroidchat.ui.screens.AboutScreen
import com.hoeteam.opendroidchat.ui.screens.LegalScreen
import com.hoeteam.opendroidchat.ui.screens.LicenseScreen
import com.hoeteam.opendroidchat.ui.theme.OpenDroidChatTheme
import com.hoeteam.opendroidchat.viewmodel.ChatPhase
import com.hoeteam.opendroidchat.viewmodel.ChatViewModel
import com.hoeteam.opendroidchat.viewmodel.ChatViewModelFactory
import com.hoeteam.opendroidchat.viewmodel.ThemeViewModel
import com.hoeteam.opendroidchat.viewmodel.ThemeViewModelFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.core.view.WindowCompat

class MainActivity : AppCompatActivity() {
    private var jankStats: JankStats? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Import the previous Asitdo identity and transcript before constructing the new ViewModels.
        // This reads the old database only; it never deletes or modifies the legacy Room file.
        migrateLegacyAsitdoData()

        // 在 setContent 之前同步应用已保存的语言设置
        applySavedLanguageSync()

        // 预热 DataStore：在 Activity 创建时触发 DataStore 文件加载，
        // 确保第一个 Flow 订阅时数据已在内存中，避免冷启动 IO 延迟
        prewarmDataStore()

        setContent {
            // 初始化主题 ViewModel
            val themeViewModel: ThemeViewModel = viewModel(factory = ThemeViewModelFactory(this@MainActivity))
            val themeMode by themeViewModel.themeMode.collectAsState()
            val appFontScale by themeViewModel.fontScale.collectAsState()
            val systemDarkTheme = isSystemInDarkTheme()
            val isDarkTheme = when (themeMode) {
                com.hoeteam.opendroidchat.data.ThemeMode.SYSTEM -> systemDarkTheme
                com.hoeteam.opendroidchat.data.ThemeMode.LIGHT -> false
                com.hoeteam.opendroidchat.data.ThemeMode.DARK -> true
            }
            val currentDensity = LocalDensity.current

            // 更新检查状态
            var updateCheckResult by remember { mutableStateOf<UpdateCheckResult?>(null) }
            var showUpdateDialog by remember { mutableStateOf(false) }
            val updateManager = remember { UpdateManager(this@MainActivity) }

            // Preserve system dp density and multiply only the user's text scale preference.
            CompositionLocalProvider(
                LocalDensity provides Density(
                    density = currentDensity.density,
                    fontScale = currentDensity.fontScale * appFontScale
                )
            ) {
            // Resolve SYSTEM mode from Android on every system-appearance change.
            OpenDroidChatTheme(darkTheme = isDarkTheme) {
                SideEffect {
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !isDarkTheme
                        isAppearanceLightNavigationBars = !isDarkTheme
                    }
                }
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    MainNavigation(themeViewModel)

                    // 自动更新检查对话框
                    if (showUpdateDialog && updateCheckResult?.hasUpdate == true) {
                        val result = updateCheckResult!!
                        val versionTag = result.latestVersion ?: ""

                        AlertDialog(
                            onDismissRequest = { showUpdateDialog = false },
                            shape = RoundedCornerShape(24.dp),
                            title = {
                                Text(
                                    text = stringResource(R.string.update_dialog_title),
                                    fontWeight = FontWeight.ExtraBold
                                )
                            },
                            text = {
                                Column {
                                    if (versionTag.isNotEmpty()) {
                                        Text(
                                            text = stringResource(R.string.update_dialog_new_version, versionTag),
                                            style = MaterialTheme.typography.bodyMedium
                                        )
                                    }
                                    Spacer(Modifier.height(12.dp))
                                    Text(
                                        text = stringResource(R.string.update_dialog_download_question),
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                }
                            },
                            dismissButton = {
                                Button(
                                    onClick = {
                                        updateManager.openDownloadPage(versionTag)
                                        showUpdateDialog = false
                                    },
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Icon(Icons.Default.Download, null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text(stringResource(R.string.update_dialog_download), fontWeight = FontWeight.Bold)
                                }
                            },
                            confirmButton = {
                                OutlinedButton(
                                    onClick = { showUpdateDialog = false },
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Text(stringResource(R.string.update_dialog_cancel))
                                }
                            },
                        )
                    }
                }
            }
            }

            // 启动时异步检查更新（使用 LaunchedEffect 在组合内安全启动协程）
            LaunchedEffect(Unit) {
                try {
                    // 更新检查会访问网络，且只影响一个弹窗：
                    // 放到后台并且延后执行，避免和应用启动、首屏渲染抢主线程
                    delay(3_000)
                    val settingsRepo = SettingsRepository.get(this@MainActivity)
                    val autoCheckEnabled = withContext(Dispatchers.IO) {
                        settingsRepo.autoUpdateCheckFlow.first()
                    }
                    if (!autoCheckEnabled) return@LaunchedEffect

                    val currentType = updateManager.getCurrentVersionType()
                    if (currentType == VersionType.NIGHTLY) return@LaunchedEffect

                    val result = withContext(Dispatchers.IO) {
                        updateManager.checkForUpdates(currentType)
                    }
                    if (result.hasUpdate && result.error == null) {
                        updateCheckResult = result
                        showUpdateDialog = true
                    }
                } catch (_: Exception) {
                    // 更新检查失败不影响正常使用
                }
            }
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        if (jankStats == null) {
            jankStats = JankStats.createAndTrack(window) { frameData ->
                ChatPerformanceDiagnostics.recordFrame(
                    frameDurationUiNanos = frameData.frameDurationUiNanos,
                    isJank = frameData.isJank
                )
            }
        }
        jankStats?.isTrackingEnabled = true
    }

    override fun onPause() {
        jankStats?.isTrackingEnabled = false
        super.onPause()
    }

    override fun onDestroy() {
        jankStats?.isTrackingEnabled = false
        jankStats = null
        super.onDestroy()
    }

    private fun migrateLegacyAsitdoData() {
        try {
            runBlocking(Dispatchers.IO) {
                val report = com.hoeteam.opendroidchat.data.AsitdoLegacyMigrator(applicationContext).migrate()
                android.util.Log.i(
                    "AsitdoMigration",
                    "Legacy migration: alreadyCompleted=${report.alreadyCompleted}, conversations=${report.conversationsImported}, messages=${report.messagesImported}, apiKeyImported=${report.apiKeyImported}"
                )
            }
        } catch (error: Exception) {
            // Do not block opening the app. The original key and Room database remain untouched;
            // because no completion marker is written on failure, the migration can be retried.
            android.util.Log.e("AsitdoMigration", "Legacy data migration did not complete", error)
        }
    }

    /**
     * 在 setContent 之前同步应用已保存的语言设置。
     * 使用 runBlocking 确保语言在 UI 组合之前生效。
     */
    private fun applySavedLanguageSync() {
        try {
            val languageCode = runBlocking(Dispatchers.IO) {
                val settingsRepo = SettingsRepository.get(this@MainActivity)
                settingsRepo.appLanguageFlow.first()
            }
            // 用「跟随系统」或与当前已生效的语言相同时，不要再调用 setApplicationLocales：
            // 它会触发 Activity 重建，在 onCreate 阶段重建会进入无意义的循环
            val desired = localeListFor(languageCode)
            if (desired == AppCompatDelegate.getApplicationLocales()) return
            AppCompatDelegate.setApplicationLocales(desired)
        } catch (_: Exception) {
            // 语言应用失败不影响主流程
        }
    }

    /** 语言代码 -> LocaleListCompat（空字符串表示跟随系统） */
    private fun localeListFor(languageCode: String): LocaleListCompat = when (languageCode) {
        "zh-CN" -> LocaleListCompat.forLanguageTags("zh-CN")
        "zh-TW" -> LocaleListCompat.forLanguageTags("zh-TW")
        "en" -> LocaleListCompat.forLanguageTags("en")
        else -> LocaleListCompat.getEmptyLocaleList()
    }

    /**
     * 从 DataStore 读取已保存的语言设置并应用到 AppCompatDelegate。
     */
    private fun applySavedLanguage() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val settingsRepo = SettingsRepository.get(this@MainActivity)
                val languageCode = settingsRepo.appLanguageFlow.first()
                applyLanguage(languageCode)
            } catch (_: Exception) {
                // 语言应用失败不影响主流程
            }
        }
    }

    /**
     * 根据语言代码设置 AppCompatDelegate 的区域设置。
     */
    private fun applyLanguage(languageCode: String) {
        AppCompatDelegate.setApplicationLocales(localeListFor(languageCode))
    }

    /**
     * 预加载 DataStore 数据。
     * 通过提前触发 dataStore.data 的首次读取，让 DataStore 在后台线程
     * 完成文件加载和解析，减少后续 UI 首次订阅时的等待时间。
     */
    private fun prewarmDataStore() {
        // 使用 lifecycleScope 在后台协程触发 DataStore 读取，提前将数据缓存到内存
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                // 只读取一次 DataStore 数据，触发 DataStore 完成反序列化。
                // 注意必须用 first()：collect{} + return@collect 会永久订阅，
                // 之后每次写入都会把整份设置重新读一遍
                applicationContext.dataStore.data.first()
            } catch (_: Exception) {
                // 预读取失败不影响主流程，UI 层会正常读取
            }
        }
    }
}

// ------------------- Navigation Destinations -------------------

object Destinations {
    const val CHAT_SCREEN = "chat"
    const val MODEL_SETTINGS = "settings"
    const val MODEL_EDIT = "edit_model/{modelId}"
    const val SETTINGS_SCREEN = "app_settings"
    const val ABOUT_SCREEN = "about_app"
    const val LICENSE_SCREEN = "license_screen"
    const val ARG_MODEL_ID = "modelId"
    const val LEGAL_SCREEN = "legal"
    const val MCP_SCREEN = "mcp_servers"
    const val MCP_EDIT = "edit_mcp/{serverId}"
    const val ARG_MCP_SERVER_ID = "serverId"
}

@Composable
fun MainNavigation(themeViewModel: ThemeViewModel) {
    val navController = rememberNavController()
    val context = LocalContext.current

    val viewModel: ChatViewModel = viewModel(factory = ChatViewModelFactory(context))

    // 首次启动的法律条款同意状态
    val settingsRepository = remember { SettingsRepository.get(context) }
    // 初始为 null，等 DataStore 首次读取后再决定是否弹窗，避免老用户看到闪一下的弹窗
    val legalAccepted by produceState<Boolean?>(initialValue = null) {
        settingsRepository.legalAcceptedFlow.collect { value = it }
    }
    var legalViewed by rememberSaveable { mutableStateOf(false) }

    // History collection lives inside drawerContent below: list updates must not recompose
    // the navigation root or the streaming transcript.
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val chatPhase by viewModel.phase.collectAsState()
    val isGenerating = chatPhase != ChatPhase.Idle
    val scope = rememberCoroutineScope()

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination

    // 只要打开过法律页面，就视为已阅读，允许点击「同意并继续」
    val isViewingLegal = currentDestination?.route == Destinations.LEGAL_SCREEN
    LaunchedEffect(isViewingLegal) {
        if (isViewingLegal) legalViewed = true
    }

    // 统一的根屏幕导航逻辑
    val navigateToRootScreen: (String) -> Unit = { route ->
        navController.navigate(route) {
            // Pop up to the start destination of the graph to avoid building up a large stack
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            // Avoid multiple copies of the same destination when re-selecting the same item
            launchSingleTop = true
            // Restore state when re-selecting a previously selected item
            restoreState = true
        }
    }

    @Composable
    fun Content(modifier: Modifier = Modifier) {
        NavHost(
            navController = navController as NavHostController,
            startDestination = Destinations.CHAT_SCREEN,
            modifier = modifier.fillMaxSize()
        ) {
            // 1. 聊天界面
            composable(Destinations.CHAT_SCREEN) {
                ChatScreen(
                    viewModel = viewModel,
                    onNavigateToModelSettings = { navigateToRootScreen(Destinations.MODEL_SETTINGS) },
                    onOpenDrawer = { scope.launch { drawerState.open() } }
                )
            }

            // 2. 模型管理列表
            composable(Destinations.MODEL_SETTINGS) {
                ModelSettingsScreen(
                    viewModel = viewModel,
                    onBack = { navController.popBackStack() },
                    onNavigateToEditModel = { modelId ->
                        navController.navigate("edit_model/$modelId")
                    }
                )
            }

            // 3. 模型编辑/新增界面
            composable(
                Destinations.MODEL_EDIT,
                arguments = listOf(navArgument(Destinations.ARG_MODEL_ID) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                })
            ) { backStackEntry ->
                val modelId = backStackEntry.arguments?.getString(Destinations.ARG_MODEL_ID)

                val allModelsList by viewModel.allModels.collectAsState()

                val modelToEdit = remember(modelId) {
                    allModelsList.find { it.id == modelId }
                }

                ModelEditScreen(
                    viewModel = viewModel,
                    modelToEdit = modelToEdit, // 直接传递找到的模型对象
                    onSave = { navController.popBackStack() }
                )
            }

            // 4. 应用程序设置界面
            composable(Destinations.SETTINGS_SCREEN) {
                val themeMode by themeViewModel.themeMode.collectAsState()
                val fontScale by themeViewModel.fontScale.collectAsState()

                SettingsScreen(
                    themeMode = themeMode,
                    onThemeModeChange = themeViewModel::setThemeMode,
                    fontScale = fontScale,
                    onFontScaleChange = themeViewModel::setFontScale,
                    onNavigateToAbout = { navController.navigate(Destinations.ABOUT_SCREEN) },
                    onNavigateToChat = { navigateToRootScreen(Destinations.CHAT_SCREEN) },
                    onNavigateToMcp = { navController.navigate(Destinations.MCP_SCREEN) }
                )
            }

            // 5. 关于程序界面
            composable(Destinations.ABOUT_SCREEN) {
                AboutScreen(
                    onBack = { navController.popBackStack() }, // 返回到 SettingsScreen
                    onNavigateToLicense = { navController.navigate(Destinations.LICENSE_SCREEN) }, // 导航到开源许可界面
                    onNavigateToLegal = { navController.navigate(Destinations.LEGAL_SCREEN) } // 导航到法律声明页面
                )
            }

            // 6. 开源许可界面
            composable(Destinations.LICENSE_SCREEN) {
                LicenseScreen(
                    onBack = { navController.popBackStack() } // 返回到 AboutScreen
                )
            }

            // 7. 法律性和免责声明页面
            composable(Destinations.LEGAL_SCREEN) {
                LegalScreen(
                    onBack = { navController.popBackStack() } // 返回到 AboutScreen
                )
            }

            // 8. MCP 服务器管理页面
            composable(Destinations.MCP_SCREEN) {
                McpScreen(
                    viewModel = viewModel,
                    onNavigateToEditServer = { serverId ->
                        navController.navigate("edit_mcp/$serverId")
                    }
                )
            }

            // 9. MCP 服务器编辑/新增页面
            composable(
                Destinations.MCP_EDIT,
                arguments = listOf(navArgument(Destinations.ARG_MCP_SERVER_ID) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                })
            ) { backStackEntry ->
                val serverId = backStackEntry.arguments?.getString(Destinations.ARG_MCP_SERVER_ID)

                val mcpServerList by viewModel.mcpServers.collectAsState()

                val serverToEdit = remember(serverId) {
                    mcpServerList.find { it.id == serverId }
                }

                McpServerEditScreen(
                    viewModel = viewModel,
                    serverToEdit = serverToEdit,
                    onSave = { navController.popBackStack() }
                )
            }
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        // 只在聊天页允许从屏幕边缘滑出抽屉，避免干扰其它页面的手势
        gesturesEnabled = currentDestination?.route == Destinations.CHAT_SCREEN,
        drawerContent = {
            ModalDrawerSheet(
                // Keep the chat visible behind the sheet; cap the panel on larger screens.
                modifier = Modifier
                    .fillMaxWidth(0.84f)
                    .widthIn(max = 360.dp)
            ) {
                val historyState = collectConversationHistory(viewModel.conversationHistoryState)
                val activeConversationId by viewModel.activeConversationId.collectAsState()
                ConversationDrawerContent(
                    historyState = historyState,
                    activeConversationId = activeConversationId,
                    isGenerating = isGenerating,
                    onNewConversation = {
                        if (!isGenerating) {
                            viewModel.clearChat()
                            scope.launch { drawerState.close() }
                        }
                    },
                    onOpenConversation = { summary ->
                        if (!isGenerating) {
                            viewModel.openConversation(summary.id)
                            scope.launch { drawerState.close() }
                        }
                    },
                    onDeleteConversation = { summary -> viewModel.deleteConversation(summary.id) },
                    onClearAllConversations = { viewModel.deleteAllConversations() },
                    onRetryHistory = { viewModel.refreshConversations() },
                    onRenameConversation = { summary, title ->
                        viewModel.renameConversation(summary.id, title)
                    },
                    onTogglePinConversation = { summary ->
                        viewModel.setConversationPinned(summary.id, !summary.isPinned)
                    },
                    onOpenSettings = {
                        navigateToRootScreen(Destinations.SETTINGS_SCREEN)
                        scope.launch { drawerState.close() }
                    }
                )
            }
        }
    ) {
        // Main chat is the primary surface; persistent bottom/rail navigation is intentionally removed.
        Content(modifier = Modifier.appWindowInsets())
    }

    // 未同意法律条款时强制显示同意弹窗；查看条款期间隐藏，返回后继续
    if (legalAccepted == false && !isViewingLegal) {
        LegalConsentDialog(
            hasReadLegal = legalViewed,
            onViewLegal = { navController.navigate(Destinations.LEGAL_SCREEN) },
            onAgree = {
                scope.launch { settingsRepository.setLegalAccepted(true) }
            },
            onDisagree = { (context as? Activity)?.finishAffinity() }
        )
    }
}
