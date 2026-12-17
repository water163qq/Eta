package io.github.mangi.eta.agent.terminal

import android.content.Context
import io.github.mangi.eta.config.Prefs
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

internal enum class WorkspaceCleanupMode(val wireValue: String) {
    OFF("off"),
    ON_CLOSE("on_close"),
    ON_DELETE("on_delete"),
    ON_CLOSE_AND_DELETE("on_close_and_delete"),
    ;

    val cleanOnClose: Boolean get() = this == ON_CLOSE || this == ON_CLOSE_AND_DELETE
    val cleanOnDelete: Boolean get() = this == ON_DELETE || this == ON_CLOSE_AND_DELETE

    companion object {
        fun fromWire(value: String?): WorkspaceCleanupMode =
            entries.firstOrNull { it.wireValue == value } ?: OFF
    }
}

internal data class WorkspaceCleanupResult(
    val deletedEntries: Int,
    val freedBytes: Long,
    val failedEntries: Int,
) {
    val empty: Boolean get() = deletedEntries == 0 && failedEntries == 0
}

internal object WorkspaceCleanup {
    private const val MODE_KEY = "agent_workspace_cleanup_mode"
    private const val PRESERVED_MOUNT_DIR = "mounts"

    fun mode(context: Context): WorkspaceCleanupMode {
        val prefs = Prefs.localAgentPreferences() ?: return WorkspaceCleanupMode.OFF
        return WorkspaceCleanupMode.fromWire(prefs.getString(MODE_KEY, WorkspaceCleanupMode.OFF.wireValue))
    }

    fun setMode(context: Context, mode: WorkspaceCleanupMode): Boolean {
        val prefs = Prefs.localAgentPreferences() ?: return false
        return runCatching { prefs.edit().putString(MODE_KEY, mode.wireValue).commit() }.getOrDefault(false)
    }

    fun shouldCleanOnClose(context: Context): Boolean = mode(context).cleanOnClose
    fun shouldCleanOnDelete(context: Context): Boolean = mode(context).cleanOnDelete

    fun cleanWorkspace(context: Context): WorkspaceCleanupResult {
        val app = context.applicationContext
        val targets = linkedSetOf<File>()
        runCatching {
            targets += File(TerminalExecutionContext.capture(app).linuxHostWorkspacePath)
        }
        targets += File(TerminalRuntime.ROOT_WORKSPACE_PATH)
        targets += File(TerminalRuntime.userWorkspacePath)
        var deleted = 0
        var bytes = 0L
        var failed = 0
        targets.map { runCatching { it.canonicalFile }.getOrDefault(it) }.distinct().forEach { root ->
            if (!root.isDirectory || Files.isSymbolicLink(root.toPath())) return@forEach
            val children = root.listFiles() ?: return@forEach
            children.forEach { child ->
                if (child.name == PRESERVED_MOUNT_DIR) return@forEach
                val result = deleteTree(child)
                deleted += result.deleted
                bytes += result.bytes
                failed += result.failed
            }
        }
        return WorkspaceCleanupResult(deleted, bytes, failed)
    }

    private data class DeleteCounts(val deleted: Int, val bytes: Long, val failed: Int)

    private fun deleteTree(file: File): DeleteCounts {
        return try {
            val path = file.toPath()
            if (Files.isSymbolicLink(path)) {
                val ok = Files.deleteIfExists(path)
                DeleteCounts(if (ok) 1 else 0, 0, 0)
            } else if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                var deleted = 0
                var bytes = 0L
                var failed = 0
                file.listFiles()?.forEach { child ->
                    val counts = deleteTree(child)
                    deleted += counts.deleted
                    bytes += counts.bytes
                    failed += counts.failed
                }
                val ok = runCatching { Files.deleteIfExists(path) }.getOrDefault(false)
                if (ok) deleted += 1 else if (file.exists()) failed += 1
                DeleteCounts(deleted, bytes, failed)
            } else {
                val size = file.length()
                val ok = runCatching { Files.deleteIfExists(path) }.getOrDefault(false)
                DeleteCounts(if (ok) 1 else 0, if (ok) size else 0, if (ok) 0 else 1)
            }
        } catch (_: Throwable) {
            DeleteCounts(0, 0, 1)
        }
    }
}
