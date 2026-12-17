package io.github.mangi.eta.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import io.github.mangi.eta.data.model.McpDiscoveryTruncation
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

@Entity(tableName = "mcp_servers")
internal data class McpServerEntity(
    @PrimaryKey val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean,
    @ColumnInfo(name = "protocol_mode") val protocolMode: String,
    @ColumnInfo(name = "authorization_type") val authorizationType: String,
    @ColumnInfo(name = "tools_json") val toolsJson: String,
    @ColumnInfo(name = "enabled_tool_names_json") val enabledToolNamesJson: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "sort_order") val sortOrder: Int,
    @ColumnInfo(name = "last_refreshed_at") val lastRefreshedAt: Long?,
    @ColumnInfo(name = "last_protocol_version") val lastProtocolVersion: String?,
    @ColumnInfo(name = "tools_expire_at") val toolsExpireAt: Long?,
    @ColumnInfo(name = "tools_truncation_reason") val toolsTruncationReason: String? = null,
    val transport: String = "http",
    @ColumnInfo(name = "stdio_command") val stdioCommand: String = "",
    @ColumnInfo(name = "stdio_args_json") val stdioArgsJson: String = "[]",
    @ColumnInfo(name = "stdio_env_json") val stdioEnvJson: String = "{}",
    val builtin: Boolean = false,
    @ColumnInfo(name = "engine_profile") val engineProfile: String = "",
    @ColumnInfo(name = "tool_timeout_seconds") val toolTimeoutSeconds: Int = 600,
    @ColumnInfo(name = "max_run_tools") val maxRunTools: Int = 0,
)

private val mcpJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

internal fun McpServerSetting.toEntity(): McpServerEntity = McpServerEntity(
    id = id,
    name = name,
    url = url,
    enabled = enabled,
    protocolMode = protocolMode,
    authorizationType = authorizationType,
    toolsJson = mcpJson.encodeToString(ListSerializer(McpToolDefinition.serializer()), tools),
    enabledToolNamesJson = mcpJson.encodeToString(SetSerializer(String.serializer()), enabledToolNames),
    createdAt = createdAt,
    sortOrder = sortOrder,
    lastRefreshedAt = lastRefreshedAt,
    lastProtocolVersion = lastProtocolVersion,
    toolsExpireAt = toolsExpireAt,
    toolsTruncationReason = toolsTruncationReason?.wireValue,
    transport = transport,
    stdioCommand = stdioCommand,
    stdioArgsJson = mcpJson.encodeToString(ListSerializer(String.serializer()), stdioArgs),
    stdioEnvJson = mcpJson.encodeToString(MapSerializer(String.serializer(), String.serializer()), stdioEnv),
    builtin = builtin,
    engineProfile = engineProfile,
    toolTimeoutSeconds = toolTimeoutSeconds,
    maxRunTools = maxRunTools,
)

internal fun McpServerEntity.toDomain(): McpServerSetting = McpServerSetting(
    id = id,
    name = name,
    url = url,
    enabled = enabled,
    protocolMode = protocolMode,
    authorizationType = authorizationType,
    tools = runCatching {
        mcpJson.decodeFromString(ListSerializer(McpToolDefinition.serializer()), toolsJson)
    }.getOrDefault(emptyList()),
    enabledToolNames = runCatching {
        mcpJson.decodeFromString(SetSerializer(String.serializer()), enabledToolNamesJson)
    }.getOrDefault(emptySet()),
    createdAt = createdAt,
    sortOrder = sortOrder,
    lastRefreshedAt = lastRefreshedAt,
    lastProtocolVersion = lastProtocolVersion,
    toolsExpireAt = toolsExpireAt,
    toolsTruncationReason = McpDiscoveryTruncation.fromWireValue(toolsTruncationReason),
    transport = transport.ifBlank { "http" },
    stdioCommand = stdioCommand,
    stdioArgs = runCatching {
        mcpJson.decodeFromString(ListSerializer(String.serializer()), stdioArgsJson)
    }.getOrDefault(emptyList()),
    stdioEnv = runCatching {
        mcpJson.decodeFromString(MapSerializer(String.serializer(), String.serializer()), stdioEnvJson)
    }.getOrDefault(emptyMap()),
    builtin = builtin,
    engineProfile = engineProfile,
    toolTimeoutSeconds = toolTimeoutSeconds,
    maxRunTools = maxRunTools,
)
