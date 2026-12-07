package dev.tcprelay.app

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

@RunWith(AndroidJUnit4::class)
class RelayServiceTest {
    @Test
    fun keepsForwardingAfterTheActivityClosesAndStopsFromNotification() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName, Manifest.permission.POST_NOTIFICATIONS
            )
        }
        val loopback = InetAddress.getByName("127.0.0.1")
        val relayPort = ServerSocket(0, 1, loopback).use { it.localPort }
        val manager = context.getSystemService(NotificationManager::class.java)
        ServerSocket(0, 1, loopback).use { upstream ->
            upstream.soTimeout = 8_000
            val settings = JSONObject()
                .put("listenIp", "127.0.0.1")
                .put("listenPort", relayPort)
                .put("targetPort", upstream.localPort)
                .put("addresses", "127.0.0.1")
            RelayFiles.write(context, settings.toString())

            try {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    scenario.onActivity { activity ->
                        activity.startForegroundService(
                            Intent(activity, RelayService::class.java).setAction(RelayService.START)
                        )
                    }
                    awaitPhase(context, "running")
                }

                Socket().use { client ->
                    client.soTimeout = 8_000
                    client.connect(InetSocketAddress(loopback, relayPort), 8_000)
                    upstream.accept().use { target ->
                        target.soTimeout = 8_000
                        val payload = byteArrayOf(1, 0, -117, 13)
                        client.getOutputStream().write(payload)
                        client.shutdownOutput()
                        assertArrayEquals(payload, target.getInputStream().readBytes())
                        target.getOutputStream().write(payload.reversedArray())
                        target.shutdownOutput()
                        assertArrayEquals(payload.reversedArray(), client.getInputStream().readBytes())
                    }
                }
                assertEquals("running", status(context).getString("phase"))

                val notification = manager.activeNotifications.single { it.id == 1 }.notification
                notification.actions.single().actionIntent.send()
                awaitPhase(context, "stopped")
                ServerSocket(relayPort, 1, loopback).use { rebound ->
                    assertEquals(relayPort, rebound.localPort)
                }
            } finally {
                manager.activeNotifications.firstOrNull { it.id == 1 }
                    ?.notification?.actions?.firstOrNull()?.actionIntent?.send()
            }
        }
    }

    private fun status(context: Context) = JSONObject(RelayStatusProvider.read(context))

    private fun awaitPhase(context: Context, expected: String) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        var state = status(context)
        while (state.getString("phase") != expected && SystemClock.elapsedRealtime() < deadline) {
            val error = state.optString("error", "")
            check(error.isEmpty() || error == "null") { error }
            SystemClock.sleep(100)
            state = status(context)
        }
        assertEquals(state.toString(), expected, state.getString("phase"))
    }
}
