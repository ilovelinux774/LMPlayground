package com.druk.lmplayground.settings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.druk.lmplayground.storage.StoragePreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import com.druk.llamacpp.tools.Tool
import com.druk.llamacpp.tools.ToolRegistry
import com.druk.lmplayground.tools.createDefault
import com.druk.lmplayground.tools.McpHttpClient
import com.druk.lmplayground.tools.McpServerStore
import com.druk.lmplayground.tools.McpOAuth
import com.druk.lmplayground.tools.McpTokenStore
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Backs the Settings → Tools screen. Reads and writes the *global default*
 * enablement for each tool (Settings → Tools). A per-model override, set from a
 * model's generation-params sheet, takes precedence at load time — see
 * [StoragePreferences.effectiveToolEnabled].
 */
class ToolsViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = StoragePreferences(app)
    private val mcpStore = McpServerStore(app)
    private val _servers = MutableStateFlow(mcpStore.all())
    val servers: StateFlow<List<McpServerStore.Server>> = _servers
    private val _mcpStatus = MutableStateFlow<String?>(null)
    val mcpStatus: StateFlow<String?> = _mcpStatus

    suspend fun connectMcp(name: String, url: String) {
        _mcpStatus.value = "Starting secure sign-in…"
        val serverId = java.util.UUID.randomUUID().toString()
        try {
            val normalized = url.trim()
            require(normalized.startsWith("https://") || normalized.startsWith("http://")) { "Enter a valid http(s) URL" }
            val app = getApplication<Application>()
            val token = withContext(Dispatchers.IO) {
                McpOAuth(app).authorize(normalized, "phone:read phone:control") { message ->
                    _mcpStatus.value = message
                    val verification = Regex("https?://[^\\s]+") .find(message)?.value?.trimEnd('.')
                    if (verification != null) runCatching {
                        app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(verification)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
            }
            McpTokenStore(app).save(serverId, token)
            _mcpStatus.value = "Approved. Loading MCP tools…"
            val tools = withContext(Dispatchers.IO) { McpHttpClient(normalized, token.accessToken).discover() }
            require(tools.isNotEmpty()) { "Authorized, but the server exposed no tools" }
            val server = McpServerStore.Server(serverId, name.trim().ifBlank { normalized }, normalized, tools)
            mcpStore.save(server)
            _servers.value = mcpStore.all()
            refreshToolCatalog()
            _mcpStatus.value = "Connected with OAuth: ${tools.size} tools. Enable tools below; reopen the chat to apply."
        } catch (e: Exception) { McpTokenStore(getApplication()).remove(serverId); _mcpStatus.value = e.message ?: "Could not connect" }
    }

    fun removeMcp(id: String) {
        McpTokenStore(getApplication()).remove(id)
        mcpStore.remove(id)
        _servers.value = mcpStore.all()
        refreshToolCatalog()
        _mcpStatus.value = "Server removed. Reopen the chat to apply changes."
    }

    /** The catalog of available tools (same set the conversation engine uses). */
    var tools: List<Tool> = ToolRegistry.createDefault(app).getAllTools()
        private set

    private val _enabled = MutableStateFlow(tools.associate { it.name to prefs.isToolEnabledDefault(it.name) })

    private fun refreshToolCatalog() {
        tools = ToolRegistry.createDefault(getApplication()).getAllTools()
        _enabled.value = tools.associate { it.name to prefs.isToolEnabledDefault(it.name) }
    }
    val enabled: StateFlow<Map<String, Boolean>> = _enabled

    fun setEnabled(toolName: String, value: Boolean) {
        prefs.setToolEnabledDefault(toolName, value)
        _enabled.value = _enabled.value.toMutableMap().apply { put(toolName, value) }
    }
}
