package io.github.mangi.eta.agent.reverse

import android.content.Context
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.mcp.McpBuiltinRegistry
import io.github.mangi.eta.agent.terminal.linux.LinuxCommandRunner
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

internal object ReverseToolCatalog {
    fun appendTo(tools: JSONArray) {
        tools.put(
            JSONObject()
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", "reverse")
                        .put(
                            "description",
                            "逆向工具箱（需要 Root + Linux Debian 环境）：apk_info 做 APK 审计（包名/版本/权限/证书 sha256/导出组件）；" +
                                "apk_diff 比较两个 APK（类/方法/权限/URL/证书变化）；apk_index 建索引、apk_search 按 kind+query 搜类/方法/字符串/URL（先 index 更稳）；" +
                                "bin_patch 按 offset+hex 打补丁（自动备份 .bak）；asm 用 rasm2 汇编/反汇编；rebuild_apk 把 apktool 解码目录回编译并签名；" +
                                "frida_template 取内置 JS 模板（ssl_unpin/root_bypass/java_method/native_export/dex_dump）；" +
                                "net_capture 启停 mitmproxy（net_action=status/start/stop, port）。APK 路径必须是 rootfs 或 /tmp 下可读路径（先把文件放到 /tmp）。",
                        )
                        .put(
                            "parameters",
                            JSONObject()
                                .put("type", "object")
                                .put(
                                    "properties",
                                    JSONObject()
                                        .put("action", stringEnum("要执行的动作。", "apk_info", "apk_diff", "apk_index", "apk_search", "bin_patch", "asm", "rebuild_apk", "frida_template", "net_capture"))
                                        .put("path", stringProp("apk_info/apk_index/apk_search 的 APK 路径；bin_patch 的文件路径。"))
                                        .put("path_a", stringProp("apk_diff 的旧 APK 路径。"))
                                        .put("path_b", stringProp("apk_diff 的新 APK 路径。"))
                                        .put("query", stringProp("apk_search 的搜索词（不区分大小写）。"))
                                        .put("kind", stringProp("apk_search 类型：all/class/method/string/url/domain，默认 all。"))
                                        .put("limit", intProp("apk_search 最多返回条数，默认 80，上限 500。"))
                                        .put("offset", stringProp("bin_patch 的偏移（十进制或 0x 十六进制）。"))
                                        .put("hex", stringProp("bin_patch 的新字节（十六进制，如 9090）。"))
                                        .put("mode", stringProp("asm 的模式：asm（默认）/disasm。"))
                                        .put("arch", stringProp("asm 的架构：arm64(默认)/arm/x86。"))
                                        .put("text", stringProp("asm 的汇编文本或待反汇编 hex。"))
                                        .put("dir", stringProp("rebuild_apk 的 apktool 解码目录。"))
                                        .put("out", stringProp("rebuild_apk 的输出 APK 路径（可选）。"))
                                        .put("keystore", stringProp("rebuild_apk 的 keystore 路径（rootfs 内）；默认 /tmp/etaclone.keystore。"))
                                        .put("ks_pass", stringProp("rebuild_apk 的 keystore 密码。"))
                                        .put("ks_alias", stringProp("rebuild_apk 的别名，默认 etaclone。"))
                                        .put("name", stringProp("frida_template 模板名：ssl_unpin/root_bypass/java_method/native_export/dex_dump。"))
                                        .put("net_action", stringProp("net_capture 的动作：status（默认）/start/stop。"))
                                        .put("port", intProp("net_capture 端口，默认 8080。"))
                                        .put("timeout_ms", intProp("命令超时毫秒，默认 120000，最多 900000。")),
                                )
                                .put("required", JSONArray().put("action"))
                                .put("additionalProperties", false),
                        ),
                ),
        )
    }

    private fun stringProp(description: String) = JSONObject().put("type", "string").put("description", description)
    private fun intProp(description: String) = JSONObject().put("type", "integer").put("description", description)
    private fun stringEnum(description: String, vararg values: String) =
        JSONObject().put("type", "string").put("description", description).put("enum", JSONArray(values.toList()))
}

internal class ReverseToolExecutor(
    private val context: Context,
) {
    fun execute(args: JSONObject): String {
        if (!RootAccess.isGranted) return error("ROOT_REQUIRED", "此操作需要 Root 授权")
        val action = args.optString("action").trim().lowercase()
        if (action.isEmpty()) return error("INVALID_ARGUMENT", "缺少 action")
        val unavailable = LinuxCommandRunner.unavailableReason(context)
        if (unavailable != null) return error("LINUX_ENVIRONMENT_NOT_READY", unavailable)
        val ctx = LinuxCommandRunner.executionContext(context)
        val rootfsPath = ctx.linuxRootfsPath ?: return error("LINUX_ENVIRONMENT_NOT_READY", "Linux 环境尚未安装")
        McpBuiltinRegistry.extractAssets(context)
        val script = File(rootfsPath, "opt/eta/tools/reverse_tool.py")
        if (!script.isFile || script.length() < 1000) {
            return error("REVERSE_TOOL_MISSING", "reverse_tool.py 尚未解出到 Linux 环境")
        }
        val payload = JSONObject(args.toString())
        if (action == "rebuild_apk") {
            val configured = payload.optString("keystore").trim()
            if (configured.isEmpty()) {
                val hostKeystore = File("/data/local/tmp/etaclone.keystore")
                if (hostKeystore.isFile) {
                    runCatching {
                        val target = File(rootfsPath, "tmp/etaclone.keystore")
                        target.parentFile?.mkdirs()
                        hostKeystore.copyTo(target, overwrite = true)
                    }
                } else {
                    runCatching {
                        val target = File(rootfsPath, "tmp/etaclone.keystore")
                        if (!target.isFile) {
                            val asset = context.applicationContext.assets.open("tools/etaclone.keystore")
                            target.parentFile?.mkdirs()
                            asset.use { input -> target.outputStream().use { output -> input.copyTo(output) } }
                        }
                    }
                }
                payload.put("keystore", "/tmp/etaclone.keystore")
            }
            if (payload.optString("ks_pass").isBlank()) payload.put("ks_pass", "etaclone123")
            if (payload.optString("ks_alias").isBlank()) payload.put("ks_alias", "etaclone")
        }
        val timeoutSeconds = (args.optLong("timeout_ms", 120_000L).coerceIn(1_000L, 900_000L) / 1000L)
        val result = LinuxCommandRunner.run(
            context = context,
            command = "cd /workspace && /usr/local/bin/python3 /opt/eta/tools/reverse_tool.py",
            timeoutSeconds = timeoutSeconds,
            stdin = payload.toString().toByteArray(Charsets.UTF_8),
            maxOutputBytes = 8 * 1024 * 1024,
        )
        val out = result.stdoutText
        val marker = out.lastIndexOf("ETA_REVERSE_JSON:")
        if (marker >= 0) {
            val jsonText = out.substring(marker + "ETA_REVERSE_JSON:".length).trim()
            val parsed = runCatching { JSONObject(jsonText) }.getOrNull()
            if (parsed != null) return parsed.toString()
        }
        return JSONObject()
            .put("ok", false)
            .put("action", action)
            .put("exit_code", result.exitCode)
            .put("timed_out", result.timedOut)
            .put("stdout", out.takeLast(4000))
            .put("stderr", result.stderrText.takeLast(2000))
            .toString()
    }

    private fun error(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()
}
