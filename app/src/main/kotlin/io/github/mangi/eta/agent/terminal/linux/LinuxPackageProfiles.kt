package io.github.mangi.eta.agent.terminal.linux

import android.content.Context
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import io.github.mangi.eta.agent.terminal.LinuxDistribution
import io.github.mangi.eta.agent.terminal.terminalEnvironment

internal enum class PackageProfileInstallStage {
    CHECKING,
    DOWNLOADING,
    INSTALLING,
    COMPLETE,
}

internal data class PackageProfileInstallProgress(
    val stage: PackageProfileInstallStage,
    val downloadedBytes: Long = 0,
    val totalBytes: Long = 0,
)

internal sealed interface PackageProfileInstallResult {
    data object AlreadyReady : PackageProfileInstallResult
    data object EnvironmentNotReady : PackageProfileInstallResult

    /** 依赖的 profile 尚未安装，按依赖链先装它。 */
    data class DependencyMissing(val profileId: String) : PackageProfileInstallResult
    data object Installed : PackageProfileInstallResult
    data class Failed(val stage: PackageProfileInstallStage) : PackageProfileInstallResult
}

internal data class LinuxPackageSpec(
    val packages: List<String> = emptyList(),
    val managedTool: ManagedLinuxTool? = null,
    val setupScript: String? = null,
)

internal data class LinuxPackageProfile(
    val id: String,
    val markerName: String,
    val revision: Int,
    val specs: Map<LinuxDistribution, LinuxPackageSpec>,
    /** 安装前必须就绪的前置 profile。 */
    val dependsOn: LinuxPackageProfile? = null,
) {
    fun spec(distribution: LinuxDistribution): LinuxPackageSpec = requireNotNull(specs[distribution])
}

internal object LinuxPackageProfiles {
    val PYTHON = LinuxPackageProfile(
        id = "python",
        markerName = AlpineEnvironmentPaths.PYTHON_TOOLS_MARKER,
        revision = AlpineEnvironmentPaths.PYTHON_TOOLS_REVISION,
        specs = mapOf(
            LinuxDistribution.ALPINE to LinuxPackageSpec(
                managedTool = ManagedLinuxTool.UV,
                setupScript = """
                    UV_PYTHON_INSTALL_DIR=/opt/eta/python UV_PYTHON_BIN_DIR=/usr/local/bin UV_PYTHON_INSTALL_BIN=1 uv python install --default --force
                """.trimIndent(),
            ),
            LinuxDistribution.DEBIAN to LinuxPackageSpec(
                managedTool = ManagedLinuxTool.UV,
                setupScript = """
                    UV_PYTHON_INSTALL_DIR=/opt/eta/python UV_PYTHON_BIN_DIR=/usr/local/bin UV_PYTHON_INSTALL_BIN=1 uv python install --default --force
                """.trimIndent(),
            ),
        ),
    )
    val NODE = LinuxPackageProfile(
        id = "node",
        markerName = AlpineEnvironmentPaths.NODE_TOOLS_MARKER,
        revision = AlpineEnvironmentPaths.NODE_TOOLS_REVISION,
        specs = mapOf(
            LinuxDistribution.ALPINE to LinuxPackageSpec(
                packages = listOf("nodejs-current", "npm"),
            ),
            LinuxDistribution.DEBIAN to LinuxPackageSpec(
                // Node 官方 arm64 二进制链接 libatomic.so.1，归档安装不含系统依赖，需补装。
                packages = listOf("libatomic1"),
                managedTool = ManagedLinuxTool.NODE,
            ),
        ),
    )
    val SSH = LinuxPackageProfile(
        id = "ssh",
        markerName = AlpineEnvironmentPaths.SSH_TOOLS_MARKER,
        revision = AlpineEnvironmentPaths.SSH_TOOLS_REVISION,
        specs = mapOf(
            LinuxDistribution.ALPINE to LinuxPackageSpec(
                packages = listOf("openssh"),
                setupScript = "ssh-keygen -A >/dev/null 2>&1 || true",
            ),
            LinuxDistribution.DEBIAN to LinuxPackageSpec(
                packages = listOf("openssh-client", "openssh-server"),
                setupScript = "ssh-keygen -A >/dev/null 2>&1 || true",
            ),
        ),
    )
    val REVERSE = LinuxPackageProfile(
        id = "reverse-tools",
        markerName = AlpineEnvironmentPaths.REVERSE_TOOLS_MARKER,
        revision = AlpineEnvironmentPaths.REVERSE_TOOLS_REVISION,
        dependsOn = PYTHON,
        specs = mapOf(
            LinuxDistribution.ALPINE to LinuxPackageSpec(
                packages = listOf(
                    "git", "file", "unzip", "zip", "xz", "upx", "patchelf", "strace", "ltrace",
                    "binutils", "gdb", "xxd", "netcat-openbsd", "socat", "nmap", "tcpdump",
                    "tshark", "binwalk", "wabt", "yq", "jq", "ripgrep", "fd", "vim", "nano",
                    "less", "htop", "procps", "coreutils", "util-linux", "findutils", "diffutils",
                    "patch", "make", "gcc", "g++", "musl-dev", "python3-dev", "libffi-dev",
                    "openssl-dev", "gcompat", "squashfs-tools", "cpio", "p7zip", "sqlmap",
                    "radare2", "radare2-libs", "apktool", "yara", "bind-tools", "whois",
                    "net-tools", "tcpflow", "ffuf", "gobuster", "android-tools", "sigrok-cli",
                    "py3-capstone", "py3-unicorn",
                ),
                setupScript = """    set -e
    PY=/usr/local/bin/python3
    [ -x "${'$'}PY" ] || PY=python3
    UV=/usr/local/bin/uv
    [ -x "${'$'}UV" ] || UV=uv
    PIP_MIRROR=https://pypi.tuna.tsinghua.edu.cn/simple
    "${'$'}UV" pip install --python "${'$'}PY" --break-system-packages -i "${'$'}PIP_MIRROR" \
        frida==17.23.3 frida-tools==14.11.0 androguard pwntools pyelftools \
        "capstone>=5,<6" unicorn ropgadget jsbeautifier yara-python mitmproxy unblob r2pipe
    NPM=/usr/local/bin/npm
    [ -x "${'$'}NPM" ] || NPM=/usr/bin/npm
    if command -v "${'$'}NPM" >/dev/null 2>&1 || [ -x "${'$'}NPM" ]; then
        "${'$'}NPM" install -g --no-audit --no-fund js-beautify wakaru || true
    fi
    if ! command -v r2 >/dev/null 2>&1 && ! command -v radare2 >/dev/null 2>&1; then
  R2_ARCH=${'$'}(uname -m); case "${'$'}R2_ARCH" in aarch64|arm64) R2_ARCH=aarch64;; x86_64|amd64) R2_ARCH=x86_64;; *) R2_ARCH="";; esac
  if [ -n "${'$'}R2_ARCH" ]; then
    R2_COMM=https://mirrors.tuna.tsinghua.edu.cn/alpine/latest-stable/community/"${'$'}R2_ARCH"
    R2_MAIN=https://mirrors.tuna.tsinghua.edu.cn/alpine/latest-stable/main/"${'$'}R2_ARCH"
    R2_DEST=/opt/musl-r2
    rm -rf "${'$'}R2_DEST"; mkdir -p "${'$'}R2_DEST" /tmp/r2-apk || true
    curl -fsSL "${'$'}R2_COMM/APKINDEX.tar.gz" -o /tmp/r2-apk/community.tgz >/dev/null 2>&1 || true
    curl -fsSL "${'$'}R2_MAIN/APKINDEX.tar.gz" -o /tmp/r2-apk/main.tgz >/dev/null 2>&1 || true
    for REPO in community main; do
      [ -f "/tmp/r2-apk/${'$'}REPO.tgz" ] || continue
      rm -f /tmp/r2-apk/APKINDEX
      tar -xzf "/tmp/r2-apk/${'$'}REPO.tgz" -C /tmp/r2-apk APKINDEX >/dev/null 2>&1 || continue
      mv -f /tmp/r2-apk/APKINDEX "/tmp/r2-apk/APKINDEX.${'$'}REPO" 2>/dev/null || true
    done
    r2_ver() { for R in community main; do [ -f "/tmp/r2-apk/APKINDEX.${'$'}R" ] || continue; V=${'$'}(grep -A50 "^P:${'$'}1${'$'}" "/tmp/r2-apk/APKINDEX.${'$'}R" | grep -m1 "^V:" | cut -d: -f2); [ -n "${'$'}V" ] && { echo "${'$'}V ${'$'}R"; return; }; done; }
    for PKG in musl radare2 radare2-libs libzip capstone zlib lz4-libs xz-libs libgcc libxxhash libbz2 zstd-libs libcrypto3 libmagic; do
      SET=${'$'}(r2_ver "${'$'}PKG"); VER=${'$'}{SET%% *}; REPO=${'$'}{SET##* }
      [ -n "${'$'}VER" ] && [ -n "${'$'}REPO" ] && [ "${'$'}VER" != "${'$'}{SET}" ] || continue
      case "${'$'}REPO" in main) BASE="${'$'}R2_MAIN";; *) BASE="${'$'}R2_COMM";; esac
      curl -fsSL "${'$'}BASE/${'$'}PKG-${'$'}VER.apk" -o "/tmp/r2-apk/${'$'}PKG.apk" >/dev/null 2>&1 || continue
      mkdir -p "/tmp/r2-apk/x-${'$'}PKG" || continue
      if tar -xzf "/tmp/r2-apk/${'$'}PKG.apk" -C "/tmp/r2-apk/x-${'$'}PKG" >/dev/null 2>&1; then
        if [ -f "/tmp/r2-apk/x-${'$'}PKG/data.tar.gz" ]; then
          tar -xzf "/tmp/r2-apk/x-${'$'}PKG/data.tar.gz" -C "${'$'}R2_DEST" >/dev/null 2>&1 || true
        else
          tar -xzf "/tmp/r2-apk/${'$'}PKG.apk" -C "${'$'}R2_DEST" >/dev/null 2>&1 || true
        fi
      fi
    done
    if [ -d "${'$'}R2_DEST/usr/bin" ]; then
      for F in "${'$'}R2_DEST"/usr/bin/*; do
        [ -f "${'$'}F" ] || continue
        printf '%s\n' '#!/bin/sh' "exec \"${'$'}R2_DEST/lib/ld-musl-${'$'}R2_ARCH.so.1\" --library-path \"${'$'}R2_DEST/usr/lib:${'$'}R2_DEST/lib\" \"${'$'}F\" \"\${'$'}@\"" > "/usr/local/bin/${'$'}(basename "${'$'}F")"
        chmod 0755 "/usr/local/bin/${'$'}(basename "${'$'}F")"
      done
    fi
  fi
fi""",
            ),
            LinuxDistribution.DEBIAN to LinuxPackageSpec(
                packages = listOf(
                    "git", "file", "unzip", "zip", "xz-utils", "upx-ucl", "patchelf", "strace",
                    "ltrace", "binutils", "gdb", "xxd", "netcat-openbsd", "socat", "nmap",
                    "tcpdump", "tshark", "binwalk", "wabt", "yq", "jq", "ripgrep", "fd-find",
                    "vim", "nano", "less", "htop", "procps", "coreutils", "util-linux",
                    "diffutils", "patch", "make", "gcc", "g++", "python3-dev", "libffi-dev",
                    "libssl-dev", "squashfs-tools", "cpio", "p7zip-full", "sqlmap", "apktool",
                    "musl", "yara", "bind9-dnsutils", "whois", "net-tools", "tcpflow", "ffuf",
                    "gobuster", "adb", "sigrok-cli", "python3-capstone", "python3-unicorn",
                    "python3-pyelftools", "python3-pwntools", "aapt",
                ),
                setupScript = """    set -e
    PY=/usr/local/bin/python3
    [ -x "${'$'}PY" ] || PY=python3
    UV=/usr/local/bin/uv
    [ -x "${'$'}UV" ] || UV=uv
    PIP_MIRROR=https://pypi.tuna.tsinghua.edu.cn/simple
    "${'$'}UV" pip install --python "${'$'}PY" --break-system-packages -i "${'$'}PIP_MIRROR" \
        frida==17.23.3 frida-tools==14.11.0 androguard pwntools pyelftools \
        "capstone>=5,<6" unicorn ropgadget jsbeautifier yara-python mitmproxy unblob r2pipe
    NPM=/usr/local/bin/npm
    [ -x "${'$'}NPM" ] || NPM=/usr/bin/npm
    if command -v "${'$'}NPM" >/dev/null 2>&1 || [ -x "${'$'}NPM" ]; then
        "${'$'}NPM" install -g --no-audit --no-fund js-beautify wakaru || true
    fi
    if ! command -v r2 >/dev/null 2>&1 && ! command -v radare2 >/dev/null 2>&1; then
  R2_ARCH=${'$'}(uname -m); case "${'$'}R2_ARCH" in aarch64|arm64) R2_ARCH=aarch64;; x86_64|amd64) R2_ARCH=x86_64;; *) R2_ARCH="";; esac
  if [ -n "${'$'}R2_ARCH" ]; then
    R2_COMM=https://mirrors.tuna.tsinghua.edu.cn/alpine/latest-stable/community/"${'$'}R2_ARCH"
    R2_MAIN=https://mirrors.tuna.tsinghua.edu.cn/alpine/latest-stable/main/"${'$'}R2_ARCH"
    R2_DEST=/opt/musl-r2
    rm -rf "${'$'}R2_DEST"; mkdir -p "${'$'}R2_DEST" /tmp/r2-apk || true
    curl -fsSL "${'$'}R2_COMM/APKINDEX.tar.gz" -o /tmp/r2-apk/community.tgz >/dev/null 2>&1 || true
    curl -fsSL "${'$'}R2_MAIN/APKINDEX.tar.gz" -o /tmp/r2-apk/main.tgz >/dev/null 2>&1 || true
    for REPO in community main; do
      [ -f "/tmp/r2-apk/${'$'}REPO.tgz" ] || continue
      rm -f /tmp/r2-apk/APKINDEX
      tar -xzf "/tmp/r2-apk/${'$'}REPO.tgz" -C /tmp/r2-apk APKINDEX >/dev/null 2>&1 || continue
      mv -f /tmp/r2-apk/APKINDEX "/tmp/r2-apk/APKINDEX.${'$'}REPO" 2>/dev/null || true
    done
    r2_ver() { for R in community main; do [ -f "/tmp/r2-apk/APKINDEX.${'$'}R" ] || continue; V=${'$'}(grep -A50 "^P:${'$'}1${'$'}" "/tmp/r2-apk/APKINDEX.${'$'}R" | grep -m1 "^V:" | cut -d: -f2); [ -n "${'$'}V" ] && { echo "${'$'}V ${'$'}R"; return; }; done; }
    for PKG in musl radare2 radare2-libs libzip capstone zlib lz4-libs xz-libs libgcc libxxhash libbz2 zstd-libs libcrypto3 libmagic; do
      SET=${'$'}(r2_ver "${'$'}PKG"); VER=${'$'}{SET%% *}; REPO=${'$'}{SET##* }
      [ -n "${'$'}VER" ] && [ -n "${'$'}REPO" ] && [ "${'$'}VER" != "${'$'}{SET}" ] || continue
      case "${'$'}REPO" in main) BASE="${'$'}R2_MAIN";; *) BASE="${'$'}R2_COMM";; esac
      curl -fsSL "${'$'}BASE/${'$'}PKG-${'$'}VER.apk" -o "/tmp/r2-apk/${'$'}PKG.apk" >/dev/null 2>&1 || continue
      mkdir -p "/tmp/r2-apk/x-${'$'}PKG" || continue
      if tar -xzf "/tmp/r2-apk/${'$'}PKG.apk" -C "/tmp/r2-apk/x-${'$'}PKG" >/dev/null 2>&1; then
        if [ -f "/tmp/r2-apk/x-${'$'}PKG/data.tar.gz" ]; then
          tar -xzf "/tmp/r2-apk/x-${'$'}PKG/data.tar.gz" -C "${'$'}R2_DEST" >/dev/null 2>&1 || true
        else
          tar -xzf "/tmp/r2-apk/${'$'}PKG.apk" -C "${'$'}R2_DEST" >/dev/null 2>&1 || true
        fi
      fi
    done
    if [ -d "${'$'}R2_DEST/usr/bin" ]; then
      for F in "${'$'}R2_DEST"/usr/bin/*; do
        [ -f "${'$'}F" ] || continue
        printf '%s\n' '#!/bin/sh' "exec \"${'$'}R2_DEST/lib/ld-musl-${'$'}R2_ARCH.so.1\" --library-path \"${'$'}R2_DEST/usr/lib:${'$'}R2_DEST/lib\" \"${'$'}F\" \"\${'$'}@\"" > "/usr/local/bin/${'$'}(basename "${'$'}F")"
        chmod 0755 "/usr/local/bin/${'$'}(basename "${'$'}F")"
      done
    fi
  fi
fi""",
            ),
        ),
    )
    val ALL = listOf(PYTHON, NODE, SSH, REVERSE)
}

internal fun linuxPackageProfileReady(rootfs: File, profile: LinuxPackageProfile): Boolean {
    val marker = File(rootfs, profile.markerName)
    if (!marker.isFile) return false
    return marker.useLines { lines ->
        lines.any { line -> line.trim() == "profile=${profile.revision}" }
    }
}

/** 为当前选中的发行版按需安装单个工具 profile；成功后只写对应完成标记。 */
internal class LinuxPackageProfileInstaller(
    private val context: Context,
    private val distribution: LinuxDistribution,
    private val profile: LinuxPackageProfile,
) {
    private val rootfs = LinuxEnvironmentPaths.rootfsDir(context, distribution)
    private val managedToolInstaller = PinnedLinuxToolInstaller(context)

    fun isReady(): Boolean = linuxPackageProfileReady(rootfs, profile)

    suspend fun install(
        onProgress: suspend (PackageProfileInstallProgress) -> Unit = {},
    ): PackageProfileInstallResult {
        installMutex.lock()
        return try {
            installLocked(onProgress)
        } finally {
            installMutex.unlock()
        }
    }

    private suspend fun installLocked(
        onProgress: suspend (PackageProfileInstallProgress) -> Unit,
    ): PackageProfileInstallResult = withContext(Dispatchers.IO) {
        if (isReady()) return@withContext PackageProfileInstallResult.AlreadyReady
        onProgress(PackageProfileInstallProgress(PackageProfileInstallStage.CHECKING))
        if (!LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath) ||
            !File(rootfs, AlpineEnvironmentPaths.COMMON_TOOLS_MARKER).isFile
        ) {
            return@withContext PackageProfileInstallResult.EnvironmentNotReady
        }
        profile.dependsOn?.let { dependency ->
            if (!linuxPackageProfileReady(rootfs, dependency)) {
                return@withContext PackageProfileInstallResult.DependencyMissing(dependency.id)
            }
        }

        val spec = profile.spec(distribution)
        spec.managedTool?.let { tool ->
            val installed = managedToolInstaller.install(
                tool = tool,
                distribution = distribution,
                rootfs = rootfs,
            ) { downloadedBytes, totalBytes ->
                onProgress(
                    PackageProfileInstallProgress(
                        stage = PackageProfileInstallStage.DOWNLOADING,
                        downloadedBytes = downloadedBytes,
                        totalBytes = totalBytes,
                    ),
                )
            }
            if (!installed) {
                return@withContext PackageProfileInstallResult.Failed(
                    PackageProfileInstallStage.DOWNLOADING,
                )
            }
        }

        val packageHelper = when (distribution) {
            LinuxDistribution.ALPINE -> "/usr/local/bin/eta-apk"
            LinuxDistribution.DEBIAN -> "/usr/local/bin/eta-apt"
        }
        onProgress(PackageProfileInstallProgress(PackageProfileInstallStage.INSTALLING))
        if (spec.packages.isNotEmpty()) {
            val installResult = InstallerShellRunner.run(
                command = "$packageHelper install ${spec.packages.joinToString(" ")}",
                timeoutSeconds = INSTALL_TIMEOUT_SECONDS,
                environment = distribution.terminalEnvironment,
                linuxRootfsPath = rootfs.absolutePath,
            )
            if (installResult.exitCode != 0) {
                val launchFailure = LinuxLaunchDiagnostics.extractFailureTag(installResult.exitCode, installResult.output)
                AndroidAgentLogger.info(
                    "Package profile action=install_packages distribution=${distribution.wireName} profile=${profile.id} " +
                        "outcome=failed exitCode=${installResult.exitCode} outputChars=${installResult.output.length}" +
                        (launchFailure?.let { " failure=$it" }.orEmpty()),
                )
                return@withContext PackageProfileInstallResult.Failed(
                    PackageProfileInstallStage.INSTALLING,
                )
            }
        }

        val activateCommand = buildString {
            append("set -e\n")
            spec.setupScript?.let { script -> append(script).append('\n') }
            append("cat > /").append(profile.markerName).append(" <<'ETA_PROFILE_EOF'\n")
            append("profile=").append(profile.revision).append('\n')
            append("ETA_PROFILE_EOF\n")
            append("chmod 0644 /").append(profile.markerName).append(" || exit 71")
        }
        val result = InstallerShellRunner.run(
            command = activateCommand,
            timeoutSeconds = INSTALL_TIMEOUT_SECONDS,
            environment = distribution.terminalEnvironment,
            linuxRootfsPath = rootfs.absolutePath,
        )
        val launchFailure = LinuxLaunchDiagnostics.extractFailureTag(result.exitCode, result.output)
        AndroidAgentLogger.info(
            "Package profile action=activate distribution=${distribution.wireName} profile=${profile.id} " +
                "outcome=${if (result.exitCode == 0) "succeeded" else "failed"} " +
                "exitCode=${result.exitCode} outputChars=${result.output.length}" +
                (launchFailure?.let { " failure=$it" }.orEmpty()),
        )
        if (result.exitCode != 0) {
            return@withContext PackageProfileInstallResult.Failed(PackageProfileInstallStage.INSTALLING)
        }

        onProgress(PackageProfileInstallProgress(PackageProfileInstallStage.COMPLETE))
        PackageProfileInstallResult.Installed
    }

    companion object {
        private const val INSTALL_TIMEOUT_SECONDS = 1800L
        private val installMutex = Mutex()
    }
}
