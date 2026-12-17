package com.druk.lmplayground.tools

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URI
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/** OAuth 2.0 device authorization for MCP protected-resource servers. */
class McpOAuth(private val context: Context) {
    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()

    data class Tokens(val accessToken: String, val refreshToken: String?, val tokenEndpoint: String, val clientId: String)

    fun authorize(mcpUrl: String, scopes: String, prompt: (String) -> Unit): Tokens {
        val resourceMetadataUrl = "${origin(mcpUrl)}/.well-known/oauth-protected-resource"
        val resourceMeta = getJson(resourceMetadataUrl)
        val authServer = resourceMeta.optJSONArray("authorization_servers")?.optString(0)?.takeIf { it.isNotBlank() } ?: origin(mcpUrl)
        val authMeta = getJson("${authServer.trimEnd('/')}/.well-known/oauth-authorization-server")
        val registerUrl = authMeta.optString("registration_endpoint", "${authServer.trimEnd('/')}/oauth/register")
        val deviceUrl = authMeta.optString("device_authorization_endpoint", "${authServer.trimEnd('/')}/oauth/device")
        val tokenUrl = authMeta.optString("token_endpoint", "${authServer.trimEnd('/')}/oauth/token")

        val registration = postJson(registerUrl, JSONObject()
            .put("client_name", "LM Playground")
            .put("grant_types", org.json.JSONArray().put("urn:ietf:params:oauth:grant-type:device_code").put("refresh_token"))
            .put("token_endpoint_auth_method", "none"))
        val clientId = registration.getString("client_id")
        val deviceForm = FormBody.Builder().add("client_id", clientId).add("scope", scopes)
            .add("resource", mcpUrl).build()
        val deviceRequest = Request.Builder().url(deviceUrl).post(deviceForm).build()
        val device = http.newCall(deviceRequest).execute().use { r ->
            val body = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw IllegalStateException("Device authorization failed (HTTP ${r.code}): $body")
            JSONObject(body)
        }
        val userCode = device.optString("user_code").ifBlank { throw IllegalStateException("OAuth server did not return a user code") }
        val verifyUrl = device.optString("verification_uri_complete").ifBlank { device.optString("verification_uri") }
        val interval = device.optLong("interval", 5L).coerceIn(2L, 30L)
        val expiresAt = System.currentTimeMillis() + device.optLong("expires_in", 600L) * 1000L
        prompt("Approve this connection in your browser. Enter code $userCode at $verifyUrl")

        while (System.currentTimeMillis() < expiresAt) {
            Thread.sleep(interval * 1000L)
            val tokenForm = FormBody.Builder()
                .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                .add("device_code", device.getString("device_code"))
                .add("client_id", clientId)
                .add("resource", mcpUrl).build()
            val req = Request.Builder().url(tokenUrl).post(tokenForm).build()
            http.newCall(req).execute().use { response ->
                val body = response.body?.string().orEmpty()
                val json = runCatching { JSONObject(body) }.getOrNull()
                if (response.isSuccessful && json?.has("access_token") == true) {
                    return Tokens(json.getString("access_token"), json.optString("refresh_token").takeIf { it.isNotBlank() }, tokenUrl, clientId)
                }
                when (json?.optString("error")) {
                    "authorization_pending" -> Unit
                    "slow_down" -> Thread.sleep(5000)
                    "access_denied" -> throw IllegalStateException("OAuth approval was denied")
                    "expired_token" -> throw IllegalStateException("OAuth device code expired. Connect again.")
                    else -> if (json != null) throw IllegalStateException(json.optString("error_description", json.optString("error")))
                        else if (!response.isSuccessful) throw IllegalStateException("OAuth token request failed (HTTP ${response.code})")
                }
            }
        }
        throw IllegalStateException("OAuth device code expired. Connect again.")
    }

    private fun origin(url: String): String {
        val uri = URI(url)
        require(uri.scheme == "https" || uri.scheme == "http") { "MCP URL must use HTTP or HTTPS" }
        return "${uri.scheme}://${uri.rawAuthority}"
    }

    private fun getJson(url: String): JSONObject {
        val request = Request.Builder().url(url).get().build()
        return http.newCall(request).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw IllegalStateException("OAuth discovery failed (HTTP ${r.code}) at $url")
            JSONObject(text)
        }
    }

    private fun postJson(url: String, json: JSONObject): JSONObject {
        val request = Request.Builder().url(url).post(json.toString().toRequestBody("application/json".toMediaType())).build()
        return http.newCall(request).execute().use { r ->
            val body = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw IllegalStateException("OAuth client registration failed (HTTP ${r.code}): $body")
            JSONObject(body)
        }
    }

    companion object { private const val KEY_ALIAS = "lmplayground_mcp_oauth" }
}

/** AES-GCM protected token storage backed by the Android Keystore. */
class McpTokenStore(context: Context) {
    private val prefs = context.getSharedPreferences("mcp_oauth_tokens", Context.MODE_PRIVATE)
    private fun key(): javax.crypto.SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("lmplayground_mcp_oauth", null) as? javax.crypto.SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder("lmplayground_mcp_oauth", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build())
        return generator.generateKey()
    }
    fun save(serverId: String, tokens: McpOAuth.Tokens) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val json = JSONObject().put("access", tokens.accessToken).put("refresh", tokens.refreshToken)
            .put("tokenUrl", tokens.tokenEndpoint).put("clientId", tokens.clientId).toString().toByteArray()
        val packed = cipher.iv + cipher.doFinal(json)
        prefs.edit().putString(serverId, Base64.encodeToString(packed, Base64.NO_WRAP)).apply()
    }
    fun accessToken(serverId: String): String? = try {
        val packed = Base64.decode(prefs.getString(serverId, null), Base64.NO_WRAP)
        val iv = packed.copyOfRange(0, 12)
        val clear = Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv)); doFinal(packed.copyOfRange(12, packed.size)) }
        JSONObject(String(clear)).getString("access")
    } catch (_: Exception) { null }
    fun remove(serverId: String) { prefs.edit().remove(serverId).apply() }
}
