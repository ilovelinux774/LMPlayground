package com.druk.lmplayground.tools

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Small private app-local store for remote MCP Streamable HTTP connections. */
class McpServerStore(context: Context) {
    private val prefs = context.getSharedPreferences("mcp_servers", Context.MODE_PRIVATE)

    data class Server(val id: String, val name: String, val url: String, val tools: List<McpToolInfo> = emptyList())
    data class McpToolInfo(val name: String, val description: String, val schema: String)

    fun all(): List<Server> = try {
        val arr = JSONArray(prefs.getString("servers", "[]"))
        (0 until arr.length()).map { i ->
            val item = arr.getJSONObject(i)
            val toolArr = item.optJSONArray("tools") ?: JSONArray()
            val tools = (0 until toolArr.length()).map { j ->
                val t = toolArr.getJSONObject(j)
                McpToolInfo(t.getString("name"), t.optString("description"), t.optJSONObject("inputSchema")?.toString() ?: "{\"type\":\"object\"}")
            }
            Server(item.getString("id"), item.getString("name"), item.getString("url"), tools)
        }
    } catch (_: Exception) { emptyList() }

    fun save(server: Server) {
        val next = all().filterNot { it.id == server.id } + server
        val arr = JSONArray()
        next.forEach { s ->
            val tools = JSONArray()
            s.tools.forEach { t -> tools.put(JSONObject().put("name", t.name).put("description", t.description).put("inputSchema", JSONObject(t.schema))) }
            arr.put(JSONObject().put("id", s.id).put("name", s.name).put("url", s.url).put("tools", tools))
        }
        prefs.edit().putString("servers", arr.toString()).apply()
    }

    fun remove(id: String) { saveAll(all().filterNot { it.id == id }) }
    private fun saveAll(servers: List<Server>) {
        val old = all()
        prefs.edit().putString("servers", "[]").apply()
        servers.forEach(::save)
    }
}
