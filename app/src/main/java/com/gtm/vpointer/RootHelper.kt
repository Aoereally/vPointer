package com.gtm.vpointer

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.InputStreamReader

object RootHelper {

    @Volatile
    var isRootGranted: Boolean = false
        private set

    /**
     * 请求 Root 权限（会触发 Magisk / KernelSU / APatch 授权弹窗）
     */
    suspend fun requestRoot(): Boolean = withContext(Dispatchers.IO) {
        val result = exec("id")
        val granted = result.contains("uid=0")
        isRootGranted = granted
        granted
    }

    /**
     * 以 Root 权限执行单条或多条 Shell 命令
     */
    suspend fun exec(vararg commands: String): String = withContext(Dispatchers.IO) {
        val output = StringBuilder()
        var process: Process? = null
        try {
            process = ProcessBuilder("su").redirectErrorStream(true).start()
            DataOutputStream(process.outputStream).use { os ->
                for (cmd in commands) {
                    os.writeBytes("$cmd\n")
                }
                os.writeBytes("exit\n")
                os.flush()
            }
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    output.append(line).append("\n")
                }
            }
            process.waitFor()
        } catch (e: Exception) {
            return@withContext "ERROR: ${e.message}"
        } finally {
            process?.destroy()
        }
        output.toString().trim()
    }

    /**
     * 静默授予悬浮窗权限
     */
    suspend fun grantOverlayPermission(context: Context): Boolean {
        if (!isRootGranted) return false
        exec("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
        return true
    }

    /**
     * 一键增强：授予悬浮窗权限 + 加入电池优化白名单（防后台被杀）
     */
    suspend fun applyVPointerEnhancements(context: Context): Boolean {
        if (!isRootGranted) return false
        val pkg = context.packageName
        exec(
            "appops set $pkg SYSTEM_ALERT_WINDOW allow",
            "dumpsys deviceidle whitelist +$pkg"
        )
        return true
    }
}
