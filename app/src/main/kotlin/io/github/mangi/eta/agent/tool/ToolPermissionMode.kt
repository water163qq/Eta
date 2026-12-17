package io.github.mangi.eta.agent.tool

import android.content.Context
import io.github.mangi.eta.config.Prefs

internal enum class ToolPermissionMode(val wireValue: String, val label: String) {
    FULL("full", "完全权限"),
    WORKSPACE("workspace", "工作区内修改"),
    READ_ONLY("read_only", "仅可查看"),
    ;

    companion object {
        fun fromWire(value: String?): ToolPermissionMode =
            entries.firstOrNull { it.wireValue == value } ?: FULL
    }
}

internal object ToolPermissionPolicy {
    private const val PREF_KEY = "agent_permission_mode"

    fun current(context: Context): ToolPermissionMode {
        val prefs = Prefs.localAgentPreferences() ?: return ToolPermissionMode.FULL
        return ToolPermissionMode.fromWire(prefs.getString(PREF_KEY, ToolPermissionMode.FULL.wireValue))
    }

    fun set(context: Context, mode: ToolPermissionMode): Boolean {
        val prefs = Prefs.localAgentPreferences() ?: return false
        return runCatching { prefs.edit().putString(PREF_KEY, mode.wireValue).commit() }.getOrDefault(false)
    }

    fun isAllowed(mode: ToolPermissionMode, toolName: String): Boolean = when (mode) {
        ToolPermissionMode.FULL -> true
        ToolPermissionMode.WORKSPACE -> toolName in READ_ONLY_TOOLS || toolName in WORKSPACE_WRITE_TOOLS
        ToolPermissionMode.READ_ONLY -> toolName in READ_ONLY_TOOLS
    }

    private val WORKSPACE_WRITE_TOOLS = setOf(
        "write_file", "edit_file", "memory_write", "character_memory_write", "skills_install_from_github",
    )

    private val READ_ONLY_TOOLS = setOf(
        "device_status", "device_info", "get_current_context", "network_info", "inspect_app",
        "get_device_environment", "get_logging_state", "get_setting", "get_flashlight", "get_display_state",
        "get_sound_state", "get_device_state", "get_hotspot", "top_memory_apps", "top_storage_apps",
        "get_logcat", "get_health_summary", "get_current_location", "observe_screen", "wait_for_text",
        "wait_for_package", "wait", "search_apps", "get_clipboard", "conversation_history", "conversation_list",
        "browser_use", "web_search", "fetch_url", "search_media", "search_audio", "search_recordings",
        "search_files", "search_calendar_events", "search_contacts", "search_call_history", "search_messages",
        "search_downloads", "search_notes", "search_coloros_recordings", "search_recording_summaries",
        "search_system_memories", "search_saved_places", "search_personal_orders", "search_qq_chat_images",
        "search_wechat_chat_images", "recent_notifications", "search_notification_history", "recent_app_activity",
        "app_usage_summary", "list_alarms", "list_active_timers", "list_calendars", "read_calendar_event",
        "calendar_get", "note_get", "read_note", "read_personal_item", "summarize_bills", "personal_search",
        "read_file", "read_image", "list_directory", "stat_file", "glob_files", "grep_files",
        "memory_get", "skills_list", "skills_read", "skills_read_resource", "skills_list_curated",
        "skills_inspect_github", "character_memory_get", "subagent", "scheduled_tasks", "generate_image",
        "read_credentials", "wifi_credentials", "search_clipboard_history",
    )
}
