package io.github.mangi.eta.agent.frida

import android.content.Context
import android.util.Log
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.RootAccess
import java.io.File
import java.security.MessageDigest

internal enum class FridaServerState { RUNNING, STOPPED, ABSENT, NO_ROOT, FAILED, UNKNOWN }

internal object FridaServerManager {
    private const val TAG = "EtaFrida"
    private const val ASSET = "frida/frida-server-17.23.3-android-arm64"
    private const val FILE_NAME = "frida-server-17.23.3"
    private const val EXPECTED_SIZE = 59_175_728L
    private const val EXPECTED_SHA256 = "8887fb3dc84222416e2cdde706a10037c920df01d7858025168739d926c2fe17"
    private const val DEVICE_PATH = "/data/local/tmp/frida-server"

    fun status(context: Context): FridaServerState {
        if (!RootAccess.isGranted) return FridaServerState.NO_ROOT
        val executor = BoundedRootCommandExecutor(AndroidAgentLogger)
        return try {
            val result = executor.execute(
                command = "if [ -x $DEVICE_PATH ]; then if [ -n \"\$(pidof frida-server 2>/dev/null)\" ]; then echo FRIDA_RUNNING; else echo FRIDA_STOPPED; fi; else echo FRIDA_ABSENT; fi",
                timeoutMillis = 15_000,
                maxOutputBytes = 4096,
            )
            when {
                result.errorCode == "ROOT_REQUIRED" -> FridaServerState.NO_ROOT
                !result.ok -> FridaServerState.UNKNOWN
                result.stdout.contains("FRIDA_RUNNING") -> FridaServerState.RUNNING
                result.stdout.contains("FRIDA_STOPPED") -> FridaServerState.STOPPED
                result.stdout.contains("FRIDA_ABSENT") -> FridaServerState.ABSENT
                else -> FridaServerState.UNKNOWN
            }
        } catch (_: Throwable) {
            FridaServerState.UNKNOWN
        } finally {
            executor.close()
        }
    }

    fun extractBinary(context: Context): File? {
        val app = context.applicationContext
        val target = File(app.filesDir, FILE_NAME)
        if (target.isFile && target.length() == EXPECTED_SIZE && sha256(target) == EXPECTED_SHA256) {
            target.setExecutable(true, false)
            return target
        }
        return runCatching {
            val temp = File(app.filesDir, "$FILE_NAME.tmp")
            app.assets.open(ASSET).use { input ->
                temp.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
            }
            if (temp.length() != EXPECTED_SIZE || sha256(temp) != EXPECTED_SHA256) {
                temp.delete()
                Log.w(TAG, "frida-server asset verify failed")
                return null
            }
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            target.setExecutable(true, false)
            target
        }.getOrNull()
    }

    suspend fun ensureRunning(context: Context): FridaServerState {
        if (!RootAccess.isGranted) return FridaServerState.NO_ROOT
        val current = status(context)
        if (current == FridaServerState.RUNNING) return current
        val binary = extractBinary(context) ?: return FridaServerState.FAILED
        val executor = BoundedRootCommandExecutor(AndroidAgentLogger)
        return try {
            val quoted = "'" + binary.absolutePath.replace("'", "'\\''") + "'"
            val command = "B=$DEVICE_PATH; cp $quoted \"\$B.new\" || exit 1; chmod 0755 \"\$B.new\" || exit 1; mv -f \"\$B.new\" \"\$B\" || exit 1; " +
                "for P in \$(pidof frida-server 2>/dev/null); do kill \"\$P\" 2>/dev/null || true; done; sleep 1; " +
                "for P in \$(pidof frida-server 2>/dev/null); do kill -9 \"\$P\" 2>/dev/null || true; done; " +
                "if command -v setsid >/dev/null 2>&1; then setsid \"\$B\" </dev/null >/dev/null 2>&1 & " +
                "elif command -v nohup >/dev/null 2>&1; then nohup \"\$B\" </dev/null >/dev/null 2>&1 & " +
                "else \"\$B\" </dev/null >/dev/null 2>&1 & fi; sleep 2; " +
                "if [ -n \"\$(pidof frida-server 2>/dev/null)\" ]; then echo FRIDA_RUNNING; exit 0; fi; echo FRIDA_NOT_RUNNING; exit 1"
            val result = executor.execute(command, timeoutMillis = 30_000, maxOutputBytes = 8192)
            when {
                result.errorCode == "ROOT_REQUIRED" -> FridaServerState.NO_ROOT
                result.stdout.contains("FRIDA_RUNNING") -> FridaServerState.RUNNING
                result.stdout.contains("FRIDA_NOT_RUNNING") || result.exitCode != 0 -> FridaServerState.STOPPED
                else -> FridaServerState.FAILED
            }
        } catch (_: Throwable) {
            FridaServerState.FAILED
        } finally {
            executor.close()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
