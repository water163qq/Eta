package io.github.mangi.eta.agent.frida

import android.content.Context
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.mcp.McpBuiltinRegistry
import io.github.mangi.eta.agent.terminal.linux.LinuxCommandRunner
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

internal object FridaToolCatalog {
    fun appendTo(tools: JSONArray) {
        tools.put(
            JSONObject()
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", "frida")
                        .put(
                            "description",
                            "Frida 动态逆向（frida-server 需已启动；设置→Frida Server）。action=status 查看 frida-server/环境；" +
                                "ps 列出进程（filter 过滤）；apps 列出可启动应用；run_script 对目标进程或包名加载 JavaScript hook 脚本并收集 send() 消息（duration_ms 控制等待）。" +
                                "spawn 后可用 pid 再 run_script。脚本可用 Java.perform/Java.use、Module.findExportByName 等 Frida API。",
                        )
                        .put(
                            "parameters",
                            JSONObject()
                                .put("type", "object")
                                .put(
                                    "properties",
                                    JSONObject()
                                        .put("action", JSONObject().put("type", "string").put("description", "要执行的动作。")
                                            .put("enum", JSONArray(listOf("status", "ps", "apps", "spawn", "attach", "run_script", "kill", "devices"))))
                                        .put("target", stringProp("目标：spawn 为包名；attach/run_script 为 pid 或进程名。"))
                                        .put("pid", intProp("进程 PID（attach/run_script 用；与 target 二选一）。"))
                                        .put("filter", stringProp("ps 的进程名过滤（不区分大小写）。"))
                                        .put("script", stringProp("要注入的 Frida JavaScript 脚本源码。"))
                                        .put("duration_ms", intProp("run_script 等待收集 send 消息的毫秒数，默认 5000，最多 60000。"))
                                        .put("timeout_ms", intProp("命令超时毫秒，默认 30000，最多 120000。"))
                                        .put("args", stringProp("传给脚本的可选 JSON 参数（脚本里用 global.ETA_ARGS 读取）。")),
                                )
                                .put("required", JSONArray().put("action"))
                                .put("additionalProperties", false),
                        ),
                ),
        )
    }

    private fun stringProp(description: String) = JSONObject().put("type", "string").put("description", description)
    private fun intProp(description: String) = JSONObject().put("type", "integer").put("description", description)
}

internal class FridaToolExecutor(
    private val context: Context,
) {
    fun execute(args: JSONObject): String {
        val action = args.optString("action").trim().lowercase()
        if (action.isEmpty()) return error("INVALID_ARGUMENT", "缺少 action")
        if (action == "status") {
            val server = FridaServerManager.status(context)
            val pythonResult = runPython(args)
            val pythonJson = runCatching { JSONObject(pythonResult) }.getOrNull()
            return JSONObject()
                .put("ok", true)
                .put("frida_server", server.name.lowercase())
                .put("python", pythonJson ?: JSONObject().put("error", pythonResult.take(500)))
                .toString()
        }
        if (!RootAccess.isGranted) return error("ROOT_REQUIRED", "此操作需要 Root 授权（用于本地 frida-server）")
        return runPython(args)
    }

    private fun runPython(args: JSONObject): String {
        val unavailable = LinuxCommandRunner.unavailableReason(context)
        if (unavailable != null) return error("LINUX_ENVIRONMENT_NOT_READY", unavailable)
        val ctx = LinuxCommandRunner.executionContext(context)
        val rootfsPath = ctx.linuxRootfsPath ?: return error("LINUX_ENVIRONMENT_NOT_READY", "Linux 环境尚未安装")
        McpBuiltinRegistry.extractAssets(context)
        val script = File(rootfsPath, "opt/eta/tools/frida_tool.py")
        if (!script.isFile || script.length() < 100) {
            runCatching {
                val asset = context.applicationContext.assets.open("tools/frida_tool.py")
                script.parentFile?.mkdirs()
                asset.use { input -> script.outputStream().use { output -> input.copyTo(output) } }
                script.setReadable(true, false)
            }
            if (!script.isFile) return error("FRIDA_TOOL_MISSING", "frida_tool.py 解出失败")
        }
        val timeoutSeconds = (args.optLong("timeout_ms", 30_000L).coerceIn(1_000L, 120_000L) / 1000L)
        val result = LinuxCommandRunner.run(
            context = context,
            command = "cd /workspace && /usr/local/bin/python3 /opt/eta/tools/frida_tool.py",
            timeoutSeconds = timeoutSeconds,
            stdin = args.toString().toByteArray(Charsets.UTF_8),
            maxOutputBytes = 2048 * 1024,
        )
        val out = result.stdoutText
        val marker = out.lastIndexOf("ETA_FRIDA_JSON:")
        if (marker >= 0) {
            val jsonText = out.substring(marker + "ETA_FRIDA_JSON:".length).trim()
            val parsed = runCatching { JSONObject(jsonText) }.getOrNull()
            if (parsed != null) return parsed.toString()
        }
        return JSONObject()
            .put("ok", false)
            .put("code", "FRIDA_COMMAND_FAILED")
            .put("exit_code", result.exitCode)
            .put("timed_out", result.timedOut)
            .put("stdout", out.takeLast(3000))
            .put("stderr", result.stderrText.takeLast(2000))
            .toString()
    }

    private fun error(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()
}
