package com.druk.lmplayground.tools

import com.druk.llamacpp.tools.Tool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Minimal MCP Streamable HTTP client; calls use standard JSON-RPC initialize and tools/call. */
class McpHttpClient(private val endpoint: String, private val accessToken: String? = null) {
    private val client = OkHttpClient.Builder().connectTimeout(12, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    private val mediaType = "application/json".toMediaType()
    private fun request(body: JSONObject, session: String? = null): okhttp3.Response {
        val req = Request.Builder().url(endpoint).header("Accept", "application/json, text/event-stream")
            .post(body.toString().toRequestBody(mediaType))
        if (session != null) req.header("MCP-Session-Id", session)
        if (!accessToken.isNullOrBlank()) req.header("Authorization", "Bearer $accessToken")
        return client.newCall(req.build()).execute()
    }

    fun discover(): List<McpServerStore.McpToolInfo> {
        val init = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "initialize")
            .put("params", JSONObject().put("protocolVersion", "2025-03-26").put("capabilities", JSONObject()).put("clientInfo", JSONObject().put("name", "LM Playground").put("version", "1.0")))
        val session = request(init).use { response ->
            if (!response.isSuccessful) throw IllegalStateException("MCP initialize failed: HTTP ${response.code}")
            response.header("MCP-Session-Id")
        }
        request(JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"), session).use { }
        val list = JSONObject().put("jsonrpc", "2.0").put("id", 2).put("method", "tools/list")
        request(list, session).use { response ->
            if (!response.isSuccessful) throw IllegalStateException("MCP tools/list failed: HTTP ${response.code}")
            val payload = response.body?.string().orEmpty()
            val text = payload.lineSequence().lastOrNull { it.startsWith("data:") }?.removePrefix("data:")?.trim() ?: payload
            val tools = JSONObject(text).getJSONObject("result").getJSONArray("tools")
            return (0 until tools.length()).map { i ->
                val t = tools.getJSONObject(i)
                McpServerStore.McpToolInfo(t.getString("name"), t.optString("description"), t.optJSONObject("inputSchema")?.toString() ?: "{\"type\":\"object\"}")
            }
        }
    }

    fun call(toolName: String, arguments: String): String = try {
        val initId = UUID.randomUUID().toString()
        val initialize = JSONObject().put("jsonrpc", "2.0").put("id", initId).put("method", "initialize")
            .put("params", JSONObject().put("protocolVersion", "2025-03-26").put("capabilities", JSONObject()).put("clientInfo", JSONObject().put("name", "LM Playground").put("version", "1.0")))
        val session = request(initialize).use { response ->
            if (!response.isSuccessful) return error("MCP initialize failed: HTTP ${response.code}")
            response.header("MCP-Session-Id")
        }
        val notify = JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized")
        request(notify, session).use { }
        val body = JSONObject().put("jsonrpc", "2.0").put("id", UUID.randomUUID().toString()).put("method", "tools/call")
            .put("params", JSONObject().put("name", toolName).put("arguments", JSONObject(arguments)))
        request(body, session).use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) error("MCP tool call failed: HTTP ${response.code}")
            else parseResponse(text)
        }
    } catch (e: Exception) { error(e.message ?: "MCP request failed") }

    private fun parseResponse(payload: String): String {
        return try {
            val jsonText = payload.lineSequence().lastOrNull { it.startsWith("data:") }?.removePrefix("data:")?.trim() ?: payload
            val result = JSONObject(jsonText).optJSONObject("result") ?: return payload
            if (result.has("isError") && result.optBoolean("isError")) error(result.optJSONArray("content")?.toString() ?: "MCP server returned an error")
            result.optJSONArray("content")?.toString() ?: result.toString()
        } catch (_: Exception) { payload }
    }

    companion object {
        private fun error(message: String) = JSONObject().put("error", message).toString()
    }
}

class McpTool(private val server: McpServerStore.Server, private val info: McpServerStore.McpToolInfo, private val tokenStore: McpTokenStore) : Tool {
    override val name = "mcp_${server.id.take(8)}_${info.name}".replace(Regex("[^A-Za-z0-9_-]"), "_").take(64)
    override val description = "MCP server ${server.name}: ${info.description.ifBlank { info.name }}"
    override val parametersSchema = info.schema
    override fun execute(arguments: String): String {
        val token = tokenStore.accessToken(server.id)
        if (token == null) return """{\"error\":\"MCP OAuth token is missing or unreadable. Remove and reconnect this server.\"}"""
        return McpHttpClient(server.url, token).call(info.name, arguments)
    }
}
