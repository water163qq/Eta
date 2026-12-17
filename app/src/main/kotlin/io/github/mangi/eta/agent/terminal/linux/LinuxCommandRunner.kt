package io.github.mangi.eta.agent.terminal.linux

import android.content.Context
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.terminal.LinuxExecutionBackend
import io.github.mangi.eta.agent.terminal.ShellProcessSupervisor
import io.github.mangi.eta.agent.terminal.TerminalExecutionContext
import io.github.mangi.eta.agent.terminal.runOneShotShell
import java.io.IOException
import java.io.InputStream

/** 用 Linux 环境执行 Eta 内部构造的命令（MCP stdio、Frida、逆向工具箱、内置依赖修复）。 */
internal object LinuxCommandRunner {
    data class OneShotResult(
        val exitCode: Int,
        val stdout: ByteArray,
        val stderr: ByteArray,
        val timedOut: Boolean,
        val stdoutTruncated: Boolean,
        val stderrTruncated: Boolean,
    ) {
        val stdoutText: String get() = stdout.toString(Charsets.UTF_8)
        val stderrText: String get() = stderr.toString(Charsets.UTF_8)
        val ok: Boolean get() = exitCode == 0 && !timedOut
    }

    class OpenProcess internal constructor(
        val supervisor: ShellProcessSupervisor,
        val process: Process,
    ) : AutoCloseable {
        override fun close() {
            runCatching { supervisor.terminateProcessTree(process) }
            runCatching { supervisor.reapProcess(process) }
            runCatching { supervisor.unregisterProcess(process) }
            runCatching { supervisor.beginClosing() }
        }
    }

    fun executionContext(context: Context): TerminalExecutionContext =
        TerminalExecutionContext.capture(context.applicationContext)

    fun unavailableReason(context: Context): String? {
        val ctx = executionContext(context)
        if (!ctx.linuxReady || ctx.linuxRootfsPath.isNullOrBlank()) {
            return "Linux 环境尚未安装（先去 设置 → Linux 工具环境 安装 Debian）"
        }
        if (ctx.linuxBackend == LinuxExecutionBackend.CHROOT && !RootAccess.isGranted) {
            return "当前 Linux 使用 Root chroot，需要 Root 授权"
        }
        return null
    }

    fun run(
        context: Context,
        command: String,
        timeoutSeconds: Long = 60,
        stdin: ByteArray? = null,
        maxOutputBytes: Int = 4 * 1024 * 1024,
    ): OneShotResult {
        val ctx = executionContext(context)
        unavailableReason(context)?.let { reason ->
            return OneShotResult(-1, ByteArray(0), reason.toByteArray(), false, false, false)
        }
        val supervisor = ShellProcessSupervisor()
        return try {
            val result = runOneShotShell(
                processSupervisor = supervisor,
                identity = ctx.linuxIdentity,
                command = command,
                timeoutSeconds = timeoutSeconds,
                stdin = stdin,
                environment = ctx.linuxEnvironment,
                linuxRootfsPath = ctx.linuxRootfsPath,
                linuxSharedMounts = ctx.sharedMounts,
                maxOutputBytes = maxOutputBytes,
            )
            OneShotResult(
                exitCode = result.exitCode,
                stdout = result.output,
                stderr = result.stderr,
                timedOut = result.exitCode == -2 || result.stderr.toString(Charsets.UTF_8).contains("超时"),
                stdoutTruncated = result.outputTruncated,
                stderrTruncated = result.stderrTruncated,
            )
        } finally {
            runCatching { supervisor.beginClosing() }
        }
    }

    fun startProcess(
        context: Context,
        command: String,
    ): OpenProcess {
        val ctx = executionContext(context)
        unavailableReason(context)?.let { throw IOException(it) }
        val rootfs = ctx.linuxRootfsPath ?: throw IOException("Linux 环境尚未安装")
        val supervisor = ShellProcessSupervisor()
        val process = supervisor.startShellProcess(
            identity = ctx.linuxIdentity,
            command = command,
            mergeStderr = false,
            environment = ctx.linuxEnvironment,
            linuxRootfsPath = rootfs,
            linuxSharedMounts = ctx.sharedMounts,
        ) ?: run {
            supervisor.beginClosing()
            throw IOException("无法在 Linux 环境中启动进程（请检查 Root 授权与 Linux 环境状态）")
        }
        return OpenProcess(supervisor, process)
    }

    fun drainBounded(input: InputStream, maxBytes: Int = 8 * 1024, sink: (String) -> Unit) {
        val buffer = ByteArray(4096)
        val collected = StringBuilder()
        while (true) {
            val read = runCatching { input.read(buffer) }.getOrDefault(-1)
            if (read <= 0) break
            if (collected.length < maxBytes) {
                collected.append(String(buffer, 0, read, Charsets.UTF_8))
                if (collected.length >= maxBytes) {
                    sink(collected.toString().takeLast(maxBytes))
                    collected.setLength(0)
                }
            }
        }
        if (collected.isNotEmpty()) sink(collected.toString())
    }
}
