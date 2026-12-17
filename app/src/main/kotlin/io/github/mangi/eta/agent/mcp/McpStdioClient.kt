package io.github.mangi.eta.agent.mcp

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.terminal.linux.LinuxCommandRunner
import io.github.mangi.eta.agent.terminal.shellQuote
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

internal class McpStdioException(message: String) : IOException(message)

internal class McpStdioClient(
    private val server: McpServerSetting,
    private val context: Context,
) : AutoCloseable {
    data class Discovery(
        val protocolVersion: String,
        val tools: List<McpToolDefinition>,
    )

    private val lifecycleLock = Any()
    private val writeLock = Any()
    private val nextId = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, CompletableFuture<JSONObject>>()
    private val stderrBuffer = StringBuilder()
    private var process: LinuxCommandRunner.OpenProcess? = null
    private var writer: BufferedWriter? = null
    private var readerThread: Thread? = null
    private var stderrThread: Thread? = null
    private var initialized = false
    private var closed = false
    @Volatile
    private var protocolVersion: String = McpProtocolMode.LEGACY

    fun discoverTools(): Discovery {
        synchronized(lifecycleLock) {
            ensureInitializedLocked()
            val tools = mutableListOf<McpToolDefinition>()
            val seenCursors = hashSetOf<String>()
            var cursor: String? = null
            repeat(MAX_PAGES) {
                val params = JSONObject()
                cursor?.let { params.put("cursor", it) }
                val result = requestLocked("tools/list", params, DISCOVERY_TIMEOUT_MS)
                val page = result.optJSONArray("tools") ?: JSONArray()
                for (index in 0 until page.length()) {
                    if (tools.size >= MAX_TOOLS) return Discovery(protocolVersion, tools)
                    val raw = page.optJSONObject(index) ?: continue
                    val name = raw.optString("name").trim()
                    if (name.isEmpty()) continue
                    val annotations = raw.optJSONObject("annotations")
                    tools += McpToolDefinition(
                        name = name,
                        title = raw.optString("title"),
                        description = raw.optString("description"),
                        inputSchemaJson = raw.optJSONObject("inputSchema")?.toString() ?: "{\"type\":\"object\"}",
                        readOnlyHint = annotations?.optBooleanOrNull("readOnlyHint"),
                        destructiveHint = annotations?.optBooleanOrNull("destructiveHint"),
                        idempotentHint = annotations?.optBooleanOrNull("idempotentHint"),
                        openWorldHint = annotations?.optBooleanOrNull("openWorldHint"),
                    )
                }
                val next = result.optString("nextCursor")
                if (next.isNullOrBlank() || !seenCursors.add(next)) {
                    return Discovery(protocolVersion, tools)
                }
                cursor = next
            }
            return Discovery(protocolVersion, tools)
        }
    }

    fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject {
        synchronized(lifecycleLock) {
            ensureInitializedLocked()
            val timeoutMs = server.toolTimeoutSeconds.coerceIn(5, 1800) * 1000L
            val params = JSONObject()
                .put("name", tool.name)
                .put("arguments", arguments)
            return requestLocked("tools/call", params, timeoutMs)
        }
    }

    override fun close() {
        val active: LinuxCommandRunner.OpenProcess?
        synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            active = process
            process = null
            writer = null
            initialized = false
        }
        runCatching { active?.process?.outputStream?.close() }
        runCatching { active?.close() }
        failPending("MCP stdio 客户端已关闭")
    }

    private fun ensureInitializedLocked() {
        if (closed) throw McpStdioException("MCP stdio 客户端已关闭")
        if (initialized) return
        val command = server.stdioCommand.trim()
        if (command.isEmpty()) throw McpStdioException("stdio 传输需要填写命令")
        if (!command.startsWith("/")) throw McpStdioException("MCP stdio 命令必须是 Linux 环境内的绝对路径")
        McpBuiltinRegistry.ensurePreparedForStdio(context, server)
        val payload = buildLaunchScript(command)
        val opened = LinuxCommandRunner.startProcess(context, payload)
        process = opened
        writer = BufferedWriter(OutputStreamWriter(opened.process.outputStream, Charsets.UTF_8))
        readerThread = Thread({ readLoop(opened) }, "mcp-stdio-reader-${server.id}").also {
            it.isDaemon = true
            it.start()
        }
        stderrThread = Thread({
            LinuxCommandRunner.drainBounded(opened.process.errorStream, 8 * 1024) { chunk ->
                synchronized(stderrBuffer) {
                    stderrBuffer.append(chunk)
                    if (stderrBuffer.length > 16 * 1024) stderrBuffer.delete(0, stderrBuffer.length - 16 * 1024)
                }
            }
        }, "mcp-stdio-stderr-${server.id}").also {
            it.isDaemon = true
            it.start()
        }
        val initParams = JSONObject()
            .put("protocolVersion", McpProtocolMode.LEGACY)
            .put("capabilities", JSONObject())
            .put("clientInfo", JSONObject().put("name", "Eta").put("version", "1.0"))
        val initResult = requestLocked("initialize", initParams, INIT_TIMEOUT_MS)
        protocolVersion = initResult.optString("protocolVersion").takeIf { it.isNotBlank() } ?: McpProtocolMode.LEGACY
        notifyLocked("notifications/initialized", JSONObject())
        initialized = true
    }

    private fun buildLaunchScript(command: String): String = buildString {
        append("mkdir -p /workspace/work /workspace/outputs && cd /workspace/work || exit 1; ")
        append("export ETA_WORKSPACE=/workspace ETA_WORKDIR=/workspace/work ETA_OUTPUTS=/workspace/outputs; ")
        append("export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin; ")
        if (server.engineProfile == "rea") {
            append("set -a; [ -f /opt/rea/provider.env ] && . /opt/rea/provider.env; set +a; ")
        }
        val ctx = LinuxCommandRunner.executionContext(context)
        if (ctx.linuxIdentity == "root") {
            append("export HOME=/root LANG=C.UTF-8; ")
        } else {
            append("export HOME=/workspace LANG=C.UTF-8; ")
        }
        server.stdioEnv.forEach { (key, value) ->
            val safeKey = key.trim()
            if (ENV_KEY_REGEX.matches(safeKey) && '\u0000' !in value) {
                append("export ").append(safeKey).append('=').append(shellQuote(value)).append("; ")
            }
        }
        append("exec ").append(shellQuote(command))
        server.stdioArgs.forEach { arg ->
            append(' ').append(shellQuote(arg))
        }
    }

    private fun readLoop(opened: LinuxCommandRunner.OpenProcess) {
        val reader = runCatching {
            BufferedReader(InputStreamReader(opened.process.inputStream, Charsets.UTF_8))
        }.getOrNull()
        if (reader == null) {
            failPending("无法读取 MCP stdio 输出")
            return
        }
        try {
            reader.use { buffered ->
                while (!closed) {
                    val line = buffered.readLine() ?: break
                    val trimmed = line.trim()
                    if (trimmed.isEmpty() || !trimmed.startsWith("{")) continue
                    val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: continue
                    val idValue = obj.opt("id")
                    if (idValue == null || idValue == JSONObject.NULL) continue
                    val id = runCatching {
                        when (idValue) {
                            is Number -> idValue.toLong()
                            is String -> idValue.toLong()
                            else -> null
                        }
                    }.getOrNull() ?: continue
                    pending.remove(id)?.complete(obj)
                }
            }
        } catch (_: Throwable) {
        } finally {
            failPending(stdioExitMessage(opened))
        }
    }

    private fun stdioExitMessage(opened: LinuxCommandRunner.OpenProcess): String {
        val exit = runCatching {
            if (opened.process.waitFor(300, TimeUnit.MILLISECONDS)) opened.process.exitValue().toString() else "?"
        }.getOrDefault("?")
        val stderr = synchronized(stderrBuffer) { stderrBuffer.toString().trim() }
        return "MCP stdio 进程已退出（exit=$exit）" + if (stderr.isNotEmpty()) "：${stderr.takeLast(300)}" else ""
    }

    private fun failPending(message: String) {
        val snapshot = pending.values.toList()
        pending.clear()
        snapshot.forEach { future -> future.completeExceptionally(McpStdioException(message)) }
    }

    private fun notifyLocked(method: String, params: JSONObject) {
        val message = JSONObject()
            .put("jsonrpc", "2.0")
            .put("method", method)
        if (params.length() > 0) message.put("params", params)
        writeLineLocked(message.toString())
    }

    private fun requestLocked(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
        if (closed) throw McpStdioException("MCP stdio 客户端已关闭")
        val id = nextId.getAndIncrement()
        val message = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", method)
            .put("params", params)
        val future = CompletableFuture<JSONObject>()
        pending[id] = future
        try {
            writeLineLocked(message.toString())
            val response = future.get(timeoutMs, TimeUnit.MILLISECONDS)
            val error = response.optJSONObject("error")
            if (error != null) {
                throw McpStdioException(
                    "MCP 协议错误：code=${error.optInt("code")} ${error.optString("message")}".trim(),
                )
            }
            val result = response.optJSONObject("result")
                ?: throw McpStdioException("MCP 响应缺少 result")
            return result
        } catch (timeout: TimeoutException) {
            pending.remove(id)
            throw McpStdioException("MCP ${method} 超时（${timeoutMs / 1000}s）")
        } catch (execution: ExecutionException) {
            val cause = execution.cause
            throw McpStdioException(cause?.message ?: "MCP ${method} 失败")
        } finally {
            pending.remove(id)
        }
    }

    private fun writeLineLocked(line: String) {
        synchronized(writeLock) {
            val out = writer ?: throw McpStdioException("MCP stdio 进程未启动")
            try {
                out.write(line)
                out.newLine()
                out.flush()
            } catch (failure: IOException) {
                throw McpStdioException("写入 MCP stdio 失败：${failure.message ?: failure.javaClass.simpleName}")
            }
        }
    }

    private fun JSONObject.optBooleanOrNull(key: String): Boolean? =
        if (has(key) && !isNull(key)) optBoolean(key) else null

    private companion object {
        const val INIT_TIMEOUT_MS = 120_000L
        const val DISCOVERY_TIMEOUT_MS = 90_000L
        const val MAX_PAGES = 50
        const val MAX_TOOLS = 4_096
        val ENV_KEY_REGEX = Regex("[A-Za-z_][A-Za-z0-9_]*")
    }
}
