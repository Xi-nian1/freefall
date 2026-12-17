package io.github.colonelpanic8.freefall

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.core.content.ContextCompat
import io.github.colonelpanic8.freefall.auth.ChatGptAccount
import io.github.colonelpanic8.freefall.auth.ChatGptAccountStore
import io.github.colonelpanic8.freefall.auth.ChatGptSignIn
import io.github.colonelpanic8.freefall.auth.SignInState
import io.github.colonelpanic8.freefall.auth.SubscriptionAccess
import io.github.colonelpanic8.freefall.control.PortalClient
import io.github.colonelpanic8.freefall.control.PortalHealth
import io.github.colonelpanic8.freefall.control.ScreenControlStatus
import io.github.colonelpanic8.freefall.control.ScreenRouteStatus
import io.github.colonelpanic8.freefall.control.ShizukuControlHost
import io.github.colonelpanic8.freefall.data.FreefallSettings
import io.github.colonelpanic8.freefall.service.FreefallService
import io.github.colonelpanic8.freefall.service.NotificationSnapshot
import io.github.colonelpanic8.freefall.skydive.AndroidSkydiveSession
import io.github.colonelpanic8.freefall.skydive.PhoneActionStep
import io.github.colonelpanic8.freefall.skydive.ScreenRoute
import io.github.colonelpanic8.freefall.skydive.ScreenWebRtcFactory
import io.github.colonelpanic8.freefall.skydive.SessionOutcome
import io.github.colonelpanic8.freefall.skydive.SessionPhase
import io.github.colonelpanic8.freefall.skydive.SessionResult
import io.github.colonelpanic8.freefall.skydive.SkydiveAgent
import io.github.colonelpanic8.freefall.skydive.SkydiveSignaling
import io.github.colonelpanic8.freefall.skydive.overlay.overlayPermissionGranted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

data class SessionUiState(
    val active: Boolean = false,
    val phase: SessionPhase = SessionPhase.CONNECTING,
    val statusLine: String = "",
    val latestReply: String? = null,
    val steps: List<PhoneActionStep> = emptyList(),
    val effects: Int = 0,
    val micMuted: Boolean = false,
    val lastResult: SessionResult? = null,
    val errorBanner: String? = null,
)

class FreefallController(
    private val app: Context,
    val settings: FreefallSettings,
    val accountStore: ChatGptAccountStore,
    val shizukuHost: ShizukuControlHost?,
    private val webRtcFactory: ScreenWebRtcFactory,
    val backgroundSince: StateFlow<Long?>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val portalHttp by lazy { OkHttpClient() }
    private val signInHelper = ChatGptSignIn(save = accountStore::save)
    private var signInJob: Job? = null

    private val mutableSession = MutableStateFlow(SessionUiState())
    val sessionState: StateFlow<SessionUiState> = mutableSession.asStateFlow()

    private val mutableScreenControl = MutableStateFlow(ScreenControlStatus())
    val screenControl: StateFlow<ScreenControlStatus> = mutableScreenControl.asStateFlow()

    val account: StateFlow<ChatGptAccount?> = accountStore.account
    val signInState: StateFlow<SignInState> = signInHelper.state

    private var activeJob: Job? = null
    private var activeAgent: SkydiveAgent? = null
    private var activeSession: AndroidSkydiveSession? = null
    private val routeErrors = mutableMapOf<String, String>()

    fun refreshScreenControl() {
        scope.launch {
            val routes =
                settings.current.backends.map { id ->
                    if (id == "portal") {
                        probePortalRoute()
                    } else {
                        probeShizukuRoute()
                    }
                }
            mutableScreenControl.value = ScreenControlStatus(routes)
        }
    }

    fun startSignIn() {
        if (signInJob?.isActive == true) return
        signInJob = scope.launch { signInHelper.run() }
    }

    fun cancelSignIn() {
        signInJob?.cancel()
        signInJob = null
        signInHelper.reset()
    }

    fun signOut() {
        cancelSignIn()
        endSession()
        accountStore.clear()
    }

    fun requestShizukuAccess() {
        val host = shizukuHost ?: return
        scope.launch {
            val result = host.requestAccess()
            if (result == ShizukuControlHost.ALLOWED) {
                routeErrors.remove("shizuku")
                mutableSession.value = mutableSession.value.copy(errorBanner = null)
            } else {
                if (host.accessStatus() == ShizukuControlHost.ALLOWED) {
                    routeErrors["shizuku"] = result
                }
                mutableSession.value = mutableSession.value.copy(errorBanner = result)
                Toast.makeText(app, result, Toast.LENGTH_LONG).show()
            }
            refreshScreenControl()
        }
    }

    fun openShizukuApp() {
        val host = shizukuHost ?: return
        if (!host.openShizukuApp()) {
            mutableSession.value = mutableSession.value.copy(errorBanner = ShizukuControlHost.OPEN_FAILED)
            Toast.makeText(app, ShizukuControlHost.OPEN_FAILED, Toast.LENGTH_LONG).show()
        }
    }

    fun restartShizukuHelper() {
        val host = shizukuHost ?: return
        scope.launch {
            val outcome = runCatching { host.restartHelper() }
            if (outcome.isSuccess) {
                routeErrors.remove("shizuku")
                mutableSession.value = mutableSession.value.copy(errorBanner = null)
                Toast.makeText(app, "屏幕控制助手已重启。", Toast.LENGTH_SHORT).show()
            } else {
                val message = outcome.exceptionOrNull()?.message ?: ShizukuControlHost.SERVER_STOPPED
                routeErrors["shizuku"] = message
                mutableSession.value = mutableSession.value.copy(errorBanner = message)
                Toast.makeText(app, message, Toast.LENGTH_LONG).show()
            }
            refreshScreenControl()
        }
    }

    fun clearErrorBanner() {
        mutableSession.value = mutableSession.value.copy(errorBanner = null)
    }

    fun startOrFollowUp(
        prompt: String?,
        returnToSharedApp: () -> Unit,
    ) {
        val clean = prompt?.trim().orEmpty()
        val runningAgent = activeAgent
        if (runningAgent != null && mutableSession.value.active) {
            if (clean.isNotEmpty()) {
                runningAgent.sendFollowUp(clean)
            }
            returnToSharedApp()
            return
        }
        if (!accountStore.signedIn) {
            mutableSession.value = mutableSession.value.copy(errorBanner = "请先登录 ChatGPT，再启动 Freefall。")
            return
        }
        mutableSession.value =
            SessionUiState(
                active = true,
                phase = SessionPhase.CONNECTING,
                statusLine = "正在启动 Freefall…",
                micMuted = !settings.current.liveMic || !hasMicPermission(),
            )
        activeJob =
            scope.launch {
                val promoted = FreefallService.ensureStarted(app)
                if (!promoted) {
                    mutableSession.value =
                        SessionUiState(
                            active = false,
                            errorBanner = "Android 未允许 Freefall 在后台运行。",
                        )
                    return@launch
                }
                val session = createSession()
                val agent = SkydiveAgent(session)
                activeSession = session
                activeAgent = agent
                returnToSharedApp()
                try {
                    val result =
                        agent.run(clean) { progress ->
                            mutableSession.value =
                                mutableSession.value.copy(
                                    active = true,
                                    phase = progress.phase,
                                    statusLine = progress.statusLine,
                                    latestReply = progress.latestReply ?: mutableSession.value.latestReply,
                                    steps = progress.steps,
                                    effects = progress.effects,
                                )
                        }
                    mutableSession.value =
                        SessionUiState(
                            active = false,
                            latestReply = result.latestReply ?: mutableSession.value.latestReply,
                            steps = result.steps,
                            effects = result.effects,
                            lastResult = result,
                            errorBanner =
                                result.summary.takeIf {
                                    result.outcome == SessionOutcome.FAILED ||
                                        result.outcome == SessionOutcome.UNKNOWN
                                },
                        )
                } catch (error: CancellationException) {
                    throw error
                } finally {
                    if (activeAgent === agent) {
                        activeAgent = null
                        activeSession = null
                        activeJob = null
                    }
                    FreefallService.stop(app)
                    refreshScreenControl()
                }
            }
    }

    fun endSession() {
        activeAgent?.cancel()
        if (activeAgent == null && mutableSession.value.active) {
            activeJob?.cancel()
            mutableSession.value = mutableSession.value.copy(active = false)
            FreefallService.stop(app)
        }
    }

    fun toggleMute() {
        activeSession?.toggleMute()
    }

    fun interruptSession(reason: String) {
        activeAgent?.cancel()
        mutableSession.value = mutableSession.value.copy(active = false, errorBanner = reason)
    }

    fun isSessionActive(): Boolean = mutableSession.value.active

    fun wantsMicrophone(): Boolean = settings.current.liveMic && hasMicPermission() && mutableSession.value.active

    fun notificationSnapshot(): NotificationSnapshot {
        val state = mutableSession.value
        val paused = backgroundSince.value == null
        val title =
            when {
                paused -> "已暂停 · 返回 Freefall 查看"
                state.phase == SessionPhase.CONNECTING -> "正在连接 · Freefall"
                state.phase == SessionPhase.ACTING -> "正在操作 · Freefall"
                state.micMuted -> "麦克风已关 · Freefall"
                else -> "正在聆听 · Freefall"
            }
        val details =
            when {
                paused -> state.latestReply ?: "Freefall 在前台时暂停共享。"
                else -> state.latestReply ?: state.statusLine.ifBlank { "正在与 Skydive 共享屏幕。" }
            }
        return NotificationSnapshot(
            title = title,
            details = details,
            pausedInApp = paused,
            micMuted = state.micMuted,
            canToggleMic = settings.current.liveMic && hasMicPermission(),
        )
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun microphoneProblem(): String? =
        when {
            !settings.current.liveMic -> "Freefall 的麦克风已关闭。"
            !hasMicPermission() -> "请允许 Freefall 使用麦克风。"
            FreefallService.microphoneRefused -> "Android 未允许在后台使用麦克风。"
            else -> null
        }

    private fun createSession(): AndroidSkydiveSession {
        val current = settings.current
        val routes =
            current.backends.mapNotNull { name ->
                val report: (String?) -> Unit = { err ->
                    if (err == null) routeErrors.remove(name) else routeErrors[name] = err
                }
                if (name == "portal") {
                    ScreenRoute(name, portalClient(), ::portalProblem, report)
                } else {
                    val host = shizukuHost ?: return@mapNotNull null
                    ScreenRoute(name, host.asTransport(), host::unavailableReason, report, host::videoFrame, supportsPinch = true)
                }
            }
        val signaling =
            SkydiveSignaling(
                access = SubscriptionAccess(accountStore),
                effort = current.effort,
                replies = if (overlayPermissionGranted(app)) SkydiveSignaling.Replies.OVERLAY else SkydiveSignaling.Replies.IN_APP,
            )
        return AndroidSkydiveSession(
            context = app,
            factory = webRtcFactory,
            signaler = signaling,
            routes = routes,
            settings = settings,
            backgroundSince = backgroundSince,
            microphone = ::microphoneProblem,
            unavailable = {
                if (!accountStore.signedIn) "你已退出 ChatGPT，会话已停止。" else null
            },
            onOpenApp = { openSettings ->
                val intent =
                    Intent(app, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        if (openSettings) putExtra(MainActivity.EXTRA_OPEN_SETTINGS, true)
                    }
                app.startActivity(intent)
            },
            onEndRequested = ::endSession,
            onMuteChanged = { muted ->
                mutableSession.value = mutableSession.value.copy(micMuted = muted)
            },
        )
    }

    private fun portalClient() =
        PortalClient(
            port = settings.current.portalPort,
            token = { settings.portalToken() ?: error("请在 Freefall 设置中保存 Portal 令牌。") },
            client = portalHttp,
        )

    private suspend fun portalHealth(): PortalHealth? {
        val token = settings.portalToken() ?: return null
        return PortalClient(settings.current.portalPort, { token }, portalHttp).health()
    }

    private suspend fun portalProblem(): String? =
        when (portalHealth()) {
            null -> "请先在设置中保存 Portal 令牌。"
            PortalHealth.READY -> null
            PortalHealth.UNAUTHORIZED -> "Portal 拒绝了已保存的令牌。"
            PortalHealth.UNREACHABLE -> "Portal 在 127.0.0.1:${settings.current.portalPort} 未响应。"
        }

    private suspend fun probeShizukuRoute(): ScreenRouteStatus {
        val host = shizukuHost
        if (host == null) {
            return ScreenRouteStatus("shizuku", "Stellar / Shizuku", ScreenRouteStatus.Health.SETUP_NEEDED, "需要 Android 11 或更高版本。")
        }
        val status = host.accessStatus()
        val label = host.managerLabel()
        val lastErr = routeErrors["shizuku"]
        return when {
            status != ShizukuControlHost.ALLOWED -> {
                ScreenRouteStatus("shizuku", label, ScreenRouteStatus.Health.SETUP_NEEDED, status)
            }

            lastErr != null -> {
                ScreenRouteStatus("shizuku", label, ScreenRouteStatus.Health.ERROR, lastErr)
            }

            else -> {
                ScreenRouteStatus("shizuku", label, ScreenRouteStatus.Health.READY, status)
            }
        }
    }

    private suspend fun probePortalRoute(): ScreenRouteStatus {
        val problem = portalProblem()
        return when {
            problem == null -> {
                ScreenRouteStatus(
                    "portal",
                    "Portal",
                    ScreenRouteStatus.Health.READY,
                    "已连接到端口 ${settings.current.portalPort}。",
                )
            }

            !settings.current.hasPortalToken -> {
                ScreenRouteStatus("portal", "Portal", ScreenRouteStatus.Health.SETUP_NEEDED, problem)
            }

            else -> {
                ScreenRouteStatus("portal", "Portal", ScreenRouteStatus.Health.ERROR, problem)
            }
        }
    }
}
