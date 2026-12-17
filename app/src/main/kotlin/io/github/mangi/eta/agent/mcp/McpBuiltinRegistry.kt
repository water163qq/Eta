package io.github.mangi.eta.agent.mcp

import android.content.Context
import android.util.Log
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.terminal.linux.AlpineEnvironmentPaths
import io.github.mangi.eta.agent.terminal.linux.LinuxCommandRunner
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths
import io.github.mangi.eta.agent.terminal.shellQuote
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpTransport
import io.github.mangi.eta.data.repository.McpServerRepository
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class BuiltinMcpSpec(
    val id: String,
    val name: String,
    val description: String,
    val command: String,
    val args: List<String>,
    val env: Map<String, String> = emptyMap(),
    val engineProfile: String = "",
    val timeoutSeconds: Int = 600,
    val order: Int,
)

/** APK 内置的 stdio MCP 服务器定义与 Linux rootfs 资产修复。 */
internal object McpBuiltinRegistry {
    private const val TAG = "EtaMcp"
    private const val MCP_MARKER_RELATIVE = "opt/eta/mcp/.eta-mcp-ready"
    private const val SETUP_REVISION = 2
    private const val ASSET_REVISION = 3
    private const val ASSET_MARKER_RELATIVE = "opt/eta/mcp/.eta-mcp-assets-v3"

    val specs: List<BuiltinMcpSpec> = listOf(
        BuiltinMcpSpec(
            id = "builtin:jadx-headless",
            name = "JADX Headless",
            description = "APK/DEX 反编译 MCP（jadx-headless-mcp 0.7.1）",
            command = "/usr/bin/java",
            args = listOf("-jar", "/opt/eta/mcp/jadx-headless-mcp-0.7.1-all.jar"),
            order = 0,
        ),
        BuiltinMcpSpec(
            id = "builtin:rea",
            name = "REA",
            description = "REA 6.10.1 逆向引擎 MCP（Node 22）",
            command = "/usr/local/bin/node22",
            args = listOf("/opt/rea/scripts/rea.mjs", "mcp"),
            engineProfile = "rea",
            order = 1,
        ),
        BuiltinMcpSpec(
            id = "builtin:frida",
            name = "Frida",
            description = "Frida 动态逆向 MCP（进程/注入脚本/脚本消息）",
            command = "/usr/local/bin/python3",
            args = listOf("/opt/eta/mcp/frida_mcp.py"),
            engineProfile = "frida",
            order = 2,
        ),
        BuiltinMcpSpec(
            id = "builtin:memory",
            name = "Memory",
            description = "知识图谱长期记忆（跨会话存储与检索）",
            command = "/usr/local/bin/python3",
            args = listOf("/opt/eta/mcp/memory_mcp.py"),
            order = 3,
        ),
        BuiltinMcpSpec(
            id = "builtin:sqlite",
            name = "SQLite",
            description = "只读分析 SQLite 数据库（表结构、分页查询）",
            command = "/usr/local/bin/python3",
            args = listOf("/opt/eta/mcp/sqlite_mcp.py"),
            order = 4,
        ),
        BuiltinMcpSpec(
            id = "builtin:git",
            name = "Git",
            description = "Git 仓库操作（状态、diff、log、分支、提交）",
            command = "/usr/local/bin/python3",
            args = listOf("/opt/eta/mcp/git_mcp.py"),
            order = 5,
        ),
        BuiltinMcpSpec(
            id = "builtin:time",
            name = "Time",
            description = "时区换算、时间加减与时长计算",
            command = "/usr/local/bin/python3",
            args = listOf("/opt/eta/mcp/time_mcp.py"),
            order = 6,
        ),
    )

    private val assetMappings = listOf(
        Triple("mcp/jadx-headless-mcp-0.7.1-all.jar", "opt/eta/mcp/jadx-headless-mcp-0.7.1-all.jar", false),
        Triple("mcp/frida_mcp.py", "opt/eta/mcp/frida_mcp.py", true),
        Triple("mcp/memory_mcp.py", "opt/eta/mcp/memory_mcp.py", true),
        Triple("mcp/sqlite_mcp.py", "opt/eta/mcp/sqlite_mcp.py", true),
        Triple("mcp/git_mcp.py", "opt/eta/mcp/git_mcp.py", true),
        Triple("mcp/time_mcp.py", "opt/eta/mcp/time_mcp.py", true),
        Triple("mcp/rea-runtime-6.10.1.tar.xz", "tmp/rea-runtime-6.10.1.tar.xz", false),
        Triple("tools/reverse_tool.py", "opt/eta/tools/reverse_tool.py", true),
        Triple("tools/frida_tool.py", "opt/eta/tools/frida_tool.py", true),
        Triple("tools/etaclone.keystore", "tmp/etaclone.keystore", false),
        Triple("apk-analysis/aapt2-static", "opt/eta/apk-analysis/current/lib/aapt2-static", true),
        Triple("apk-analysis/apksigner.jar", "opt/eta/apk-analysis/current/lib/apksigner.jar", false),
    )

    private val setupScript = """
        set -e
        export DEBIAN_FRONTEND=noninteractive
        mkdir -p /opt/eta/mcp /opt/eta/tools /opt/rea /usr/local/bin
        need_apt=0
        command -v python3 >/dev/null 2>&1 || need_apt=1
        command -v java >/dev/null 2>&1 || need_apt=1
        if [ "${'$'}need_apt" = 1 ]; then
          if command -v apt-get >/dev/null 2>&1; then
            apt-get update -qq || true
            apt-get install -y --no-install-recommends python3 python3-pip openjdk-21-jre-headless xz-utils ca-certificates curl || true
          else
            apk add --no-cache python3 py3-pip openjdk17-jre-headless xz ca-certificates curl || true
          fi
        fi
        [ -x /usr/local/bin/python3 ] || ln -sf "${'$'}(command -v python3)" /usr/local/bin/python3 || true
        if [ -f /tmp/rea-runtime-6.10.1.tar.xz ] && [ ! -f /opt/rea/scripts/rea.mjs ]; then
          tar -xJf /tmp/rea-runtime-6.10.1.tar.xz -C /opt/rea || true
        fi
        if ! command -v node22 >/dev/null 2>&1; then
          curl -fsSL -m 300 -o /tmp/node22.tar.xz https://nodejs.org/dist/v22.23.4/node-v22.23.4-linux-arm64.tar.xz || true
          if [ -s /tmp/node22.tar.xz ]; then
            mkdir -p /opt/eta/node22 && tar -xJf /tmp/node22.tar.xz -C /opt/eta/node22 --strip-components=1 && ln -sf /opt/eta/node22/bin/node /usr/local/bin/node22 || true
          fi
        fi
        python3 -c 'import frida' >/dev/null 2>&1 || (python3 -m pip install --break-system-packages -q frida==17.23.3 || true)
        chmod 0755 /opt/eta/mcp/*.py /opt/eta/tools/reverse_tool.py 2>/dev/null || true
        echo "=== done ==="
        echo "py=${'$'}(command -v python3 || true) java=${'$'}(command -v java || true) node22=${'$'}(command -v node22 || true) rea=${'$'}([ -f /opt/rea/scripts/rea.mjs ] && echo yes || echo no) frida=${'$'}(python3 -c 'import frida;print(frida.__version__)' 2>/dev/null || echo no)"
        printf 'profile=%s\n' "$SETUP_REVISION" > /opt/eta/mcp/.eta-mcp-ready
    """.trimIndent()

    @Volatile
    private var appContext: Context? = null

    fun initialize(context: Context) {
        appContext = context.applicationContext
    }

    private fun context(): Context? = appContext

    suspend fun ensureBuiltinServersSeeded() {
        val existing = McpServerRepository.servers().associateBy { it.id }
        specs.forEach { spec ->
            val current = existing[spec.id]
            if (current == null) {
                runCatching {
                    McpServerRepository.add(
                        McpServerSetting(
                            id = spec.id,
                            name = spec.name,
                            url = "",
                            enabled = true,
                            protocolMode = McpProtocolMode.LEGACY,
                            authorizationType = McpAuthorizationType.NONE,
                            transport = McpTransport.STDIO,
                            stdioCommand = spec.command,
                            stdioArgs = spec.args,
                            stdioEnv = spec.env,
                            builtin = true,
                            engineProfile = spec.engineProfile,
                            toolTimeoutSeconds = spec.timeoutSeconds,
                            sortOrder = spec.order,
                        ),
                    )
                }
            } else if (!current.builtin || current.transport != McpTransport.STDIO) {
                runCatching {
                    McpServerRepository.update(
                        current.copy(
                            builtin = true,
                            transport = McpTransport.STDIO,
                            stdioCommand = spec.command,
                            stdioArgs = spec.args,
                            stdioEnv = spec.env,
                            engineProfile = spec.engineProfile,
                            toolTimeoutSeconds = spec.timeoutSeconds,
                            url = if (current.url.isBlank()) "" else current.url,
                        ),
                    )
                }
            }
        }
    }


    suspend fun refreshBuiltinServersIfNeeded(force: Boolean = false): Int {
        ensureBuiltinServersSeeded()
        var refreshed = 0
        McpServerRepository.servers().filter { it.builtin && it.enabled }.forEach { server ->
            if (!force && server.tools.isNotEmpty() && server.lastRefreshedAt != null) return@forEach
            runCatching {
                McpServerManager.refresh(server.id)
                refreshed += 1
            }
        }
        return refreshed
    }

    /** 把 APK 中的 MCP 脚本/运行时解出到当前 Linux rootfs。 */
    fun extractAssets(context: Context, force: Boolean = false): Boolean {
        val ctx = LinuxCommandRunner.executionContext(context)
        val rootfsPath = ctx.linuxRootfsPath ?: return false
        if (!ctx.linuxReady) return false
        val rootfs = File(rootfsPath)
        val assetMarker = File(rootfs, ASSET_MARKER_RELATIVE)
        if (!force && assetMarker.isFile && runCatching {
                assetMarker.readText().trim() == "revision=$ASSET_REVISION"
            }.getOrDefault(false)
        ) {
            return true
        }
        val assets = context.applicationContext.assets
        assetMappings.forEach { (assetPath, relative, executable) ->
            try {
                val target = File(rootfs, relative)
                val parent = target.parentFile
                if (parent != null && !parent.exists()) parent.mkdirs()
                val assetSize = runCatching {
                    assets.open(assetPath).use { stream ->
                        var total = 0L
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val read = stream.read(buf)
                            if (read <= 0) break
                            total += read
                        }
                        total
                    }
                }.getOrDefault(-1L)
                if (assetSize < 0) return@forEach
                if (!target.isFile || target.length() != assetSize) {
                    val temp = File(parent, target.name + ".tmp")
                    assets.open(assetPath).use { input ->
                        temp.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
                    }
                    if (target.exists()) target.delete()
                    if (!temp.renameTo(target)) {
                        temp.copyTo(target, overwrite = true)
                        temp.delete()
                    }
                }
                if (executable) {
                    target.setReadable(true, false)
                    target.setExecutable(true, false)
                }
            } catch (failure: Throwable) {
                Log.w(TAG, "extract builtin asset failed asset=${assetPath} type=${failure.javaClass.simpleName}")
            }
        }
        runCatching {
            assetMarker.parentFile?.mkdirs()
            assetMarker.writeText("revision=$ASSET_REVISION\n")
        }
        return true
    }

    fun isSetupReady(context: Context): Boolean {
        val rootfsPath = LinuxCommandRunner.executionContext(context).linuxRootfsPath ?: return false
        val marker = File(rootfsPath, MCP_MARKER_RELATIVE)
        if (!marker.isFile) return false
        return runCatching {
            marker.useLines { lines -> lines.any { it.trim() == "profile=$SETUP_REVISION" } }
        }.getOrDefault(false)
    }

    /** 修复内置 MCP 依赖：解出资产并安装 python3/java/node22/frida 等依赖。 */
    suspend fun repairBuiltinDependencies(context: Context): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!extractAssets(app, force = true)) return@withContext false
        val result = LinuxCommandRunner.run(
            context = app,
            command = setupScript,
            timeoutSeconds = 900,
            maxOutputBytes = 256 * 1024,
        )
        if (result.ok) {
            Log.i(TAG, "builtin mcp setup ok")
            true
        } else {
            Log.w(TAG, "builtin mcp setup failed exit=${result.exitCode} timedOut=${result.timedOut} stderr=${result.stderrText.takeLast(400)}")
            false
        }
    }


    private fun repairBuiltinDependenciesBlocking(context: Context): Boolean {
        if (!extractAssets(context, force = true)) return false
        val result = LinuxCommandRunner.run(
            context = context,
            command = setupScript,
            timeoutSeconds = 900,
            maxOutputBytes = 256 * 1024,
        )
        return result.ok
    }

    fun ensurePreparedForStdio(context: Context, server: McpServerSetting) {
        if (!server.builtin) return
        extractAssets(context)
        if (!isSetupReady(context)) {
            repairBuiltinDependenciesBlocking(context)
        }
    }

    /** 每次启动时在后台静默准备；Linux 未安装或已就绪时快速返回。 */
    suspend fun prepareIfNeeded(context: Context) {
        val app = context.applicationContext
        if (!extractAssets(app)) return
        if (isSetupReady(app)) return
        repairBuiltinDependencies(app)
    }

    fun requiredAssetReady(context: Context, server: McpServerSetting): Boolean {
        val ctx = LinuxCommandRunner.executionContext(context)
        val rootfsPath = ctx.linuxRootfsPath ?: return false
        if (!ctx.linuxReady) return false
        return when (server.id) {
            "builtin:jadx-headless" -> File(rootfsPath, "opt/eta/mcp/jadx-headless-mcp-0.7.1-all.jar").isFile
            "builtin:rea" -> File(rootfsPath, "opt/rea/scripts/rea.mjs").isFile
            "builtin:frida" -> File(rootfsPath, "opt/eta/mcp/frida_mcp.py").isFile
            "builtin:memory" -> File(rootfsPath, "opt/eta/mcp/memory_mcp.py").isFile
            "builtin:sqlite" -> File(rootfsPath, "opt/eta/mcp/sqlite_mcp.py").isFile
            "builtin:git" -> File(rootfsPath, "opt/eta/mcp/git_mcp.py").isFile
            "builtin:time" -> File(rootfsPath, "opt/eta/mcp/time_mcp.py").isFile
            else -> true
        }
    }
}
