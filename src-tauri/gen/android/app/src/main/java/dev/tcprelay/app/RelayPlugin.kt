package dev.tcprelay.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.AtomicFile
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.Executors

@InvokeArg
class StartArgs {
    lateinit var json: String
}

@TauriPlugin
class RelayPlugin(private val activity: Activity) : Plugin(activity) {
    private val context = activity.applicationContext

    @Command
    fun loadSettings(invoke: Invoke) = runCommand(invoke) { RelayFiles.read(context) }

    @Command
    fun startRelay(invoke: Invoke) = runCommand(invoke) {
        val state = JSONObject(RelayStatusProvider.read(context))
        check(state.getString("phase") == "stopped") { "监听已在运行" }
        RelayFiles.write(context, invoke.parseArgs(StartArgs::class.java).json)
        context.startForegroundService(Intent(context, RelayService::class.java).setAction(RelayService.START))
        activity.runOnUiThread { requestNotificationPermission() }
        null
    }

    @Command
    fun stopRelay(invoke: Invoke) = runCommand(invoke) {
        context.startService(Intent(context, RelayService::class.java).setAction(RelayService.STOP))
        null
    }

    @Command
    fun relayStatus(invoke: Invoke) = runCommand(invoke) { RelayStatusProvider.read(context) }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33 || activity.isFinishing || activity.isDestroyed ||
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val flags = activity.getPreferences(Context.MODE_PRIVATE)
        if (!flags.getBoolean("asked_for_notifications", false)) {
            flags.edit().putBoolean("asked_for_notifications", true).apply()
            activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    private fun runCommand(invoke: Invoke, action: () -> String?) {
        worker.execute {
            try {
                val json = action()
                val reply = JSObject()
                if (json != null) reply.put("json", json)
                invoke.resolve(reply)
            } catch (error: Exception) {
                invoke.reject(error.message ?: "转发操作失败")
            }
        }
    }

    companion object {
        private val worker = Executors.newSingleThreadExecutor()
    }
}

internal object RelayFiles {
    private fun file(context: Context) = AtomicFile(File(context.filesDir, "relay-settings.json"))

    fun read(context: Context): String? = try {
        file(context).readFully().toString(Charsets.UTF_8)
    } catch (_: FileNotFoundException) {
        null
    }

    fun write(context: Context, json: String) {
        val file = file(context)
        val stream = file.startWrite()
        try {
            stream.write(json.toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }
}
