package io.github.colonelpanic8.freefall.control

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import io.github.colonelpanic8.freefall.skydive.ScreenFrame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import moe.shizuku.server.IShizukuService
import java.lang.ref.WeakReference

class ShizukuUnavailableException(
    message: String,
) : Exception(message)

internal interface ShizukuBridge {
    fun addListeners(
        onPermissionResult: (requestCode: Int, granted: Boolean) -> Unit,
        onBinderDead: () -> Unit,
        onBinderReceived: () -> Unit,
    )

    fun managers(): ControlManagers

    fun serverUid(): Int

    fun openApp(): Boolean

    fun isPreV11(): Boolean

    fun pingBinder(): Boolean

    fun permissionGranted(): Boolean

    fun requestPermission(requestCode: Int)

    fun bindUserService(connection: ServiceConnection)

    fun unbindUserService(connection: ServiceConnection)

    fun isServiceAlive(service: IDeviceControl): Boolean = service.asBinder().isBinderAlive
}

/** Package visibility controls the launch shortcut. Only a live service can report access. */
internal data class ControlManagers(
    val stellar: Boolean,
    val shizuku: Boolean,
) {
    val installed: Boolean get() = stellar || shizuku
    val label: String
        get() =
            when {
                stellar && !shizuku -> "Stellar"
                shizuku && !stellar -> "Shizuku"
                else -> "Stellar / Shizuku"
            }

    fun packages(): List<String> =
        buildList {
            if (stellar) add(STELLAR)
            if (shizuku) add(SHIZUKU)
        }

    companion object {
        const val STELLAR = "roro.stellar.manager"
        const val SHIZUKU = "moe.shizuku.privileged.api"
    }
}

@SuppressLint("NewApi")
private class AndroidShizukuBridge(
    private val applicationContext: Context,
) : ShizukuBridge {
    private val serviceArgs =
        rikka.shizuku.Shizuku
            .UserServiceArgs(ComponentName(applicationContext.packageName, ShizukuControlUserService::class.java.name))
            .daemon(false)
            .processNameSuffix("device_control")
            .tag("freefall-zh-device-control")
            .version(2)

    private var permissionListener: rikka.shizuku.Shizuku.OnRequestPermissionResultListener? = null
    private var binderDeadListener: rikka.shizuku.Shizuku.OnBinderDeadListener? = null
    private var binderReceivedListener: rikka.shizuku.Shizuku.OnBinderReceivedListener? = null

    override fun addListeners(
        onPermissionResult: (requestCode: Int, granted: Boolean) -> Unit,
        onBinderDead: () -> Unit,
        onBinderReceived: () -> Unit,
    ) {
        permissionListener =
            rikka.shizuku.Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
                onPermissionResult(requestCode, grantResult == PackageManager.PERMISSION_GRANTED)
            }
        binderDeadListener = rikka.shizuku.Shizuku.OnBinderDeadListener { onBinderDead() }
        binderReceivedListener = rikka.shizuku.Shizuku.OnBinderReceivedListener { onBinderReceived() }
        rikka.shizuku.Shizuku.addRequestPermissionResultListener(checkNotNull(permissionListener))
        rikka.shizuku.Shizuku.addBinderDeadListener(checkNotNull(binderDeadListener))
        rikka.shizuku.Shizuku.addBinderReceivedListenerSticky(checkNotNull(binderReceivedListener))
    }

    private fun installed(name: String): Boolean =
        try {
            applicationContext.packageManager.getApplicationInfo(name, 0).enabled
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }

    override fun managers() = ControlManagers(installed(ControlManagers.STELLAR), installed(ControlManagers.SHIZUKU))

    override fun serverUid(): Int = runCatching { rikka.shizuku.Shizuku.getUid() }.getOrDefault(-1)

    override fun openApp(): Boolean {
        val intents = managers().packages().mapNotNull(applicationContext.packageManager::getLaunchIntentForPackage)
        val first = intents.firstOrNull() ?: return false
        val intent =
            if (intents.size == 1) {
                first
            } else {
                Intent
                    .createChooser(first, "选择控制服务管理器")
                    .putExtra(Intent.EXTRA_INITIAL_INTENTS, intents.drop(1).toTypedArray())
            }
        return runCatching {
            applicationContext.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
    }

    override fun isPreV11(): Boolean = runCatching { rikka.shizuku.Shizuku.isPreV11() }.getOrDefault(false)

    override fun pingBinder(): Boolean = runCatching { rikka.shizuku.Shizuku.pingBinder() }.getOrDefault(false)

    // Query the live binder so changes in Stellar's compatibility layer are visible on resume.
    override fun permissionGranted(): Boolean =
        runCatching { IShizukuService.Stub.asInterface(rikka.shizuku.Shizuku.getBinder())?.checkSelfPermission() == true }
            .getOrDefault(false)

    override fun requestPermission(requestCode: Int) {
        rikka.shizuku.Shizuku.requestPermission(requestCode)
    }

    override fun bindUserService(connection: ServiceConnection) {
        rikka.shizuku.Shizuku.bindUserService(serviceArgs, connection)
    }

    override fun unbindUserService(connection: ServiceConnection) {
        rikka.shizuku.Shizuku.unbindUserService(serviceArgs, connection, true)
    }
}

@SuppressLint("NewApi")
class ShizukuControlHost internal constructor(
    private val bridge: ShizukuBridge,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val bindTimeoutMillis: Long = BIND_TIMEOUT_MILLIS,
    private val foregroundSurfaceOverride: (() -> Boolean)? = null,
    private val onAccessChanged: () -> Unit = {},
) {
    constructor(
        context: Context,
        onAccessChanged: () -> Unit = {},
    ) : this(
        bridge = AndroidShizukuBridge(context.applicationContext),
        onAccessChanged = onAccessChanged,
    )

    private var surface: WeakReference<ComponentActivity>? = null
    private var service: IDeviceControl? = null
    private var pendingPermission: CompletableDeferred<Boolean>? = null
    private var pendingBinding: CompletableDeferred<IDeviceControl>? = null
    private var permissionDenied = false

    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName,
                binder: IBinder,
            ) {
                onHelperConnected(IDeviceControl.Stub.asInterface(binder))
            }

            override fun onServiceDisconnected(name: ComponentName) {
                service = null
            }
        }

    init {
        bridge.addListeners(
            onPermissionResult = { requestCode, granted ->
                if (requestCode != PERMISSION_REQUEST_CODE) return@addListeners
                permissionDenied = !granted
                pendingPermission?.complete(granted)
                onAccessChanged()
            },
            onBinderDead = {
                service = null
                pendingPermission?.completeExceptionally(ShizukuUnavailableException(SERVER_STOPPED))
                pendingBinding?.completeExceptionally(ShizukuUnavailableException(SERVER_STOPPED))
                onAccessChanged()
            },
            onBinderReceived = {
                onAccessChanged()
            },
        )
    }

    internal fun onHelperConnected(connected: IDeviceControl) {
        service = connected
        pendingBinding?.complete(connected)
    }

    fun attach(activity: ComponentActivity) {
        surface = WeakReference(activity)
    }

    fun detach(activity: ComponentActivity) {
        if (surface?.get() === activity) surface = null
    }

    fun onHostResumed() {
        if (bridge.pingBinder() && bridge.permissionGranted()) {
            permissionDenied = false
            pendingPermission?.complete(true)
        }
    }

    fun openShizukuApp(): Boolean = hasForegroundSurface() && bridge.openApp()

    internal fun managerLabel(): String = bridge.managers().label

    private fun serviceIssue(): String? =
        when {
            !bridge.pingBinder() -> if (bridge.managers().installed) SERVER_STOPPED else NOT_INSTALLED
            bridge.isPreV11() -> UPDATE_SHIZUKU
            bridge.serverUid() != 2000 -> SHELL_REQUIRED
            else -> null
        }

    suspend fun unavailableReason(): String? =
        withContext(mainDispatcher) {
            serviceIssue() ?: when {
                bridge.permissionGranted() -> null
                permissionDenied -> PERMISSION_DENIED
                !hasForegroundSurface() -> SURFACE_REQUIRED
                else -> null
            }
        }

    suspend fun accessStatus(): String =
        withContext(mainDispatcher) {
            serviceIssue() ?: if (bridge.permissionGranted()) ALLOWED else NOT_ALLOWED
        }

    suspend fun requestAccess(): String =
        withContext(mainDispatcher) {
            try {
                requireService(interactive = true)
                ALLOWED
            } catch (error: ShizukuUnavailableException) {
                error.message ?: accessStatus()
            }
        }

    suspend fun restartHelper() {
        withContext(mainDispatcher) {
            serviceIssue()?.let { throw ShizukuUnavailableException(it) }
            service = null
            pendingBinding?.cancel()
            pendingBinding = null
            runCatching { bridge.unbindUserService(connection) }.getOrNull()
            delay(HELPER_EXIT_MILLIS)
            requireService(interactive = true)
        }
    }

    suspend fun command(
        method: String,
        params: JsonObject,
        timeoutMillis: Long = TIMEOUT_MILLIS,
    ): String {
        val helper = withContext(mainDispatcher) { requireService(interactive = false) }
        return withContext(Dispatchers.IO) { helper.command(method, params.toString(), timeoutMillis) }
    }

    internal suspend fun videoFrame(): ScreenFrame {
        val helper = withContext(mainDispatcher) { requireService(interactive = false) }
        return withContext(Dispatchers.IO) {
            val size = IntArray(2)
            val bitmap = helper.videoFrame(size, TIMEOUT_MILLIS)
            ScreenFrame(bitmap, size[0], size[1])
        }
    }

    fun asTransport(): ScreenTransport =
        object : ScreenTransport {
            override suspend fun command(command: PortalCommand) {
                val raw = command(command.method, command.params, TIMEOUT_MILLIS)
                val reply = Json.parseToJsonElement(raw).jsonObject
                if (reply["ok"]?.jsonPrimitive?.booleanOrNull != true) {
                    throw PortalCommandFailure(reply["detail"]?.jsonPrimitive?.contentOrNull.orEmpty())
                }
            }

            override suspend fun screenshot(): ByteArray {
                error("Use videoFrame() for Shizuku screen capture.")
            }
        }

    private suspend fun requireService(interactive: Boolean): IDeviceControl {
        serviceIssue()?.let { throw ShizukuUnavailableException(it) }
        if (!bridge.permissionGranted()) {
            if (!hasForegroundSurface()) throw ShizukuUnavailableException(SURFACE_REQUIRED)
            if (!requestPermission(replaceExisting = interactive)) throw ShizukuUnavailableException(PERMISSION_DENIED)
            serviceIssue()?.let { throw ShizukuUnavailableException(it) }
            if (!bridge.permissionGranted()) throw ShizukuUnavailableException(PERMISSION_DENIED)
        } else {
            permissionDenied = false
        }
        service?.takeIf { bridge.isServiceAlive(it) }?.let { return it }
        pendingBinding?.let { return awaitBinding(it) }
        val binding = CompletableDeferred<IDeviceControl>()
        pendingBinding = binding
        binding.invokeOnCompletion { if (pendingBinding === binding) pendingBinding = null }
        try {
            bridge.bindUserService(connection)
        } catch (error: Exception) {
            binding.completeExceptionally(ShizukuUnavailableException(error.message ?: SERVER_STOPPED))
        }
        return awaitBinding(binding)
    }

    private suspend fun awaitBinding(binding: CompletableDeferred<IDeviceControl>): IDeviceControl {
        val connected = withTimeoutOrNull(bindTimeoutMillis) { binding.await() }
        if (connected != null) return connected
        binding.cancel()
        runCatching { bridge.unbindUserService(connection) }.getOrNull()
        throw ShizukuUnavailableException(HELPER_TIMEOUT)
    }

    private suspend fun requestPermission(replaceExisting: Boolean): Boolean {
        if (replaceExisting) {
            pendingPermission?.cancel()
            pendingPermission = null
        } else {
            pendingPermission?.let { return it.await() }
        }
        permissionDenied = false
        val permission = CompletableDeferred<Boolean>()
        pendingPermission = permission
        permission.invokeOnCompletion { if (pendingPermission === permission) pendingPermission = null }
        try {
            bridge.requestPermission(PERMISSION_REQUEST_CODE)
        } catch (error: Exception) {
            permission.completeExceptionally(ShizukuUnavailableException(error.message ?: SERVER_STOPPED))
        }
        return permission.await()
    }

    private fun hasForegroundSurface(): Boolean {
        foregroundSurfaceOverride?.let { return it() }
        val activity = surface?.get() ?: return false
        return activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }

    companion object {
        const val NOT_INSTALLED = "未检测到 Stellar 或 Shizuku。请安装并启动其中一个，或使用本机 Portal。"
        const val OPEN_FAILED = "无法打开管理器，请手动打开 Stellar 或 Shizuku。"
        const val SERVER_STOPPED = "尚未连接控制服务。请启动服务，使用 Stellar 时请开启 Shizuku 兼容层，再返回此处。"
        const val UPDATE_SHIZUKU = "请更新控制服务，屏幕控制需要兼容 Shizuku API 11 或更高版本。"
        const val SHELL_REQUIRED = "屏幕控制需要 Shell 身份（UID 2000）。请通过 ADB 启动，或在 Stellar 中使用降权激活。也可以使用 Portal。"
        const val PERMISSION_DENIED = "授权未通过。请在管理器中为 Freefall 汉化版允许 Shizuku 接口。"
        const val SURFACE_REQUIRED = "请返回 Freefall 授权屏幕控制。"
        const val HELPER_TIMEOUT = "屏幕控制助手启动超时，请检查控制服务和授权后重试。"
        const val ALLOWED = "服务已连接，已获 Shell 模式授权。"
        const val NOT_ALLOWED = "服务已连接。请点“授权屏幕控制”，使用 Stellar 时请允许 Shizuku 接口。"

        internal const val PERMISSION_REQUEST_CODE = 62119
        private const val HELPER_EXIT_MILLIS = 300L
        private const val BIND_TIMEOUT_MILLIS = 10_000L
        private const val TIMEOUT_MILLIS = 15_000L
    }
}
