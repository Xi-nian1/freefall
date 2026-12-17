@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.colonelpanic8.freefall.control

import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.IBinder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuControlHostTest {
    @Test
    fun `running binder works even when default Shizuku package is absent`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val bridge =
                FakeShizukuBridge(
                    installed = false,
                    binderAlive = true,
                    granted = true,
                )
            val host =
                ShizukuControlHost(
                    bridge = bridge,
                    mainDispatcher = dispatcher,
                    foregroundSurfaceOverride = { true },
                )
            bridge.onBind = { host.onHelperConnected(FakeDeviceControl()) }

            assertEquals(ShizukuControlHost.ALLOWED, host.accessStatus())
            assertEquals(null, host.unavailableReason())
            assertEquals(ShizukuControlHost.ALLOWED, host.requestAccess())
        }

    @Test
    fun `stopped binder distinguishes installed Shizuku from missing Shizuku`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val installedBridge = FakeShizukuBridge(installed = true, binderAlive = false, granted = false)
            val installedHost = ShizukuControlHost(bridge = installedBridge, mainDispatcher = dispatcher)
            assertEquals(ShizukuControlHost.SERVER_STOPPED, installedHost.accessStatus())
            assertEquals(ShizukuControlHost.SERVER_STOPPED, installedHost.requestAccess())

            val missingBridge = FakeShizukuBridge(installed = false, binderAlive = false, granted = false)
            val missingHost = ShizukuControlHost(bridge = missingBridge, mainDispatcher = dispatcher)
            assertEquals(ShizukuControlHost.NOT_INSTALLED, missingHost.accessStatus())
            assertEquals(ShizukuControlHost.NOT_INSTALLED, missingHost.requestAccess())
        }

    @Test
    fun `second Allow Shizuku tap replaces stale pending permission request`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val bridge = FakeShizukuBridge(installed = true, binderAlive = true, granted = false)
            val host =
                ShizukuControlHost(
                    bridge = bridge,
                    mainDispatcher = dispatcher,
                    foregroundSurfaceOverride = { true },
                )
            bridge.onBind = { host.onHelperConnected(FakeDeviceControl()) }

            val firstAttempt = async(dispatcher) { host.requestAccess() }
            runCurrent()
            assertEquals(1, bridge.permissionRequests)

            // User dismissed the first Shizuku dialog without a callback, then tapped Allow Shizuku again.
            val secondAttempt = async(dispatcher) { host.requestAccess() }
            runCurrent()
            assertEquals(2, bridge.permissionRequests)
            assertTrue(firstAttempt.isCancelled)
            assertTrue(runCatching { firstAttempt.await() }.exceptionOrNull() is CancellationException)

            bridge.granted = true
            bridge.deliverPermissionResult(ShizukuControlHost.PERMISSION_REQUEST_CODE, granted = true)
            assertEquals(ShizukuControlHost.ALLOWED, secondAttempt.await())
        }

    @Test
    fun `binder death fails pending permission instead of hanging`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val bridge = FakeShizukuBridge(installed = true, binderAlive = true, granted = false)
            val host =
                ShizukuControlHost(
                    bridge = bridge,
                    mainDispatcher = dispatcher,
                    foregroundSurfaceOverride = { true },
                )

            val attempt = async(dispatcher) { host.requestAccess() }
            runCurrent()
            assertEquals(1, bridge.permissionRequests)

            bridge.binderAlive = false
            bridge.deliverBinderDead()
            assertEquals(ShizukuControlHost.SERVER_STOPPED, attempt.await())
        }

    @Test
    fun `host resume resolves pending permission granted in Shizuku app`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val bridge = FakeShizukuBridge(installed = true, binderAlive = true, granted = false)
            val host =
                ShizukuControlHost(
                    bridge = bridge,
                    mainDispatcher = dispatcher,
                    foregroundSurfaceOverride = { true },
                )
            bridge.onBind = { host.onHelperConnected(FakeDeviceControl()) }

            val attempt = async(dispatcher) { host.requestAccess() }
            runCurrent()
            assertEquals(1, bridge.permissionRequests)

            bridge.granted = true
            host.onHostResumed()
            assertEquals(ShizukuControlHost.ALLOWED, attempt.await())
        }

    @Test
    fun `stalled helper binding times out and allows retry`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val bridge = FakeShizukuBridge(installed = true, binderAlive = true, granted = true)
            val host =
                ShizukuControlHost(
                    bridge = bridge,
                    mainDispatcher = dispatcher,
                    bindTimeoutMillis = 500L,
                    foregroundSurfaceOverride = { true },
                )

            val firstAttempt = async(dispatcher) { host.requestAccess() }
            advanceTimeBy(600L)
            assertEquals(ShizukuControlHost.HELPER_TIMEOUT, firstAttempt.await())
            assertEquals(1, bridge.unbindCalls)

            bridge.onBind = { host.onHelperConnected(FakeDeviceControl()) }
            assertEquals(ShizukuControlHost.ALLOWED, host.requestAccess())
        }

    @Test
    fun `Stellar is recognized when stopped and does not require a second manager`() =
        runTest {
            val bridge = FakeShizukuBridge(installed = false, stellar = true, binderAlive = false)
            val host = ShizukuControlHost(bridge, StandardTestDispatcher(testScheduler), foregroundSurfaceOverride = { true })
            assertEquals("Stellar", host.managerLabel())
            assertEquals(listOf("roro.stellar.manager"), bridge.managers().packages())
            assertEquals(ShizukuControlHost.SERVER_STOPPED, host.requestAccess())
            assertEquals(0, bridge.opens)
            assertTrue(host.openShizukuApp())
            bridge.binderAlive = true
            assertEquals(ShizukuControlHost.NOT_ALLOWED, host.accessStatus())
            bridge.granted = true
            bridge.onBind = { host.onHelperConnected(FakeDeviceControl()) }
            assertEquals(ShizukuControlHost.ALLOWED, host.requestAccess())
            bridge.granted = false
            assertEquals(ShizukuControlHost.NOT_ALLOWED, host.accessStatus())
        }

    @Test
    fun `both managers offer launch choices without attributing the live binder to either`() {
        val managers = ControlManagers(stellar = true, shizuku = true)
        assertEquals("Stellar / Shizuku", managers.label)
        assertEquals(listOf("roro.stellar.manager", "moe.shizuku.privileged.api"), managers.packages())
        assertEquals("Shizuku", ControlManagers(stellar = false, shizuku = true).label)
        assertTrue(ControlManagers(stellar = false, shizuku = false).packages().isEmpty())
    }

    @Test
    fun `non shell and unknown identities cannot start screen control`() =
        runTest {
            val bridge = FakeShizukuBridge(installed = false, stellar = true)
            val host = ShizukuControlHost(bridge, StandardTestDispatcher(testScheduler), foregroundSurfaceOverride = { true })
            for (uid in listOf(0, -1, 1000)) {
                bridge.uid = uid
                assertEquals(ShizukuControlHost.SHELL_REQUIRED, host.unavailableReason())
                assertEquals(ShizukuControlHost.SHELL_REQUIRED, host.requestAccess())
                assertEquals(ShizukuControlHost.SHELL_REQUIRED, host.accessStatus())
            }
            assertEquals(0, bridge.permissionRequests)
            assertEquals(0, bridge.opens)
        }

    private class FakeShizukuBridge(
        var installed: Boolean = true,
        var binderAlive: Boolean = true,
        var granted: Boolean = false,
        var preV11: Boolean = false,
        var stellar: Boolean = false,
        var uid: Int = 2000,
    ) : ShizukuBridge {
        var permissionRequests = 0
        var opens = 0
        var unbindCalls = 0
        var onBind: (() -> Unit)? = null

        private var permissionResultCallback: ((Int, Boolean) -> Unit)? = null
        private var binderDeadCallback: (() -> Unit)? = null

        override fun addListeners(
            onPermissionResult: (requestCode: Int, granted: Boolean) -> Unit,
            onBinderDead: () -> Unit,
            onBinderReceived: () -> Unit,
        ) {
            permissionResultCallback = onPermissionResult
            binderDeadCallback = onBinderDead
        }

        override fun managers() = ControlManagers(stellar, installed)

        override fun serverUid(): Int = uid

        override fun openApp(): Boolean {
            opens++
            return managers().installed
        }

        override fun isPreV11(): Boolean = preV11

        override fun pingBinder(): Boolean = binderAlive

        override fun permissionGranted(): Boolean = granted

        override fun requestPermission(requestCode: Int) {
            permissionRequests++
        }

        override fun bindUserService(connection: ServiceConnection) {
            onBind?.invoke()
        }

        override fun unbindUserService(connection: ServiceConnection) {
            unbindCalls++
        }

        override fun isServiceAlive(service: IDeviceControl): Boolean = true

        fun deliverPermissionResult(
            requestCode: Int,
            granted: Boolean,
        ) {
            permissionResultCallback?.invoke(requestCode, granted)
        }

        fun deliverBinderDead() {
            binderDeadCallback?.invoke()
        }
    }

    private class FakeDeviceControl : IDeviceControl {
        override fun asBinder(): IBinder? = null

        override fun destroy() = Unit

        override fun command(
            method: String?,
            params: String?,
            timeoutMillis: Long,
        ): String = """{"ok":true}"""

        override fun videoFrame(
            screenSize: IntArray?,
            timeoutMillis: Long,
        ): Bitmap? = null
    }
}
