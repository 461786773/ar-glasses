package com.goolton.g520.glasses

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * 眼镜端 OAuth 登录：先取 code，再换 access_token。
 * 生产域名走 mTLS，客户端证书在系统侧提供。
 */
class AuthRepository(
    private val baseUrl: String = AuthConfig.BASE_URL,
    private val clientId: String = AuthConfig.CLIENT_ID,
    private val clientSecret: String = AuthConfig.CLIENT_SECRET,
    private val redirectUri: String = AuthConfig.REDIRECT_URI
) {
    interface Callback {
        fun onLoggedIn(accessToken: String, refreshToken: String)
        fun onError(message: String)
    }

    fun login(callback: Callback) {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val code = fetchCode()
                val tokens = exchangeToken(code)
                CoroutineScope(Dispatchers.Main).launch {
                    callback.onLoggedIn(tokens.first, tokens.second)
                }
            } catch (e: Exception) {
                Log.e(TAG, "login", e)
                CoroutineScope(Dispatchers.Main).launch {
                    callback.onError(e.message ?: "登录失败")
                }
            }
        }
    }

    private fun fetchCode(): String {
        val state = UUID.randomUUID().toString()
        val query = buildString {
            append("response_type=code")
            append("&client_id=").append(URLEncoder.encode(clientId, "UTF-8"))
            append("&redirect_uri=").append(URLEncoder.encode(redirectUri, "UTF-8"))
            append("&state=").append(state)
        }
        val url = URL("$baseUrl/ms-midground-user/api/v1.0/user/auth/get/code?$query")
        val connection = open(url, "GET", null)
        val response = readResponse(connection)
        val code = JSONObject(response).optJSONObject("data")?.optString("code").orEmpty()
        if (code.isEmpty()) throw IllegalStateException("没有拿到登录 code")
        return code
    }

    private fun exchangeToken(code: String): Pair<String, String> {
        val body = JSONObject()
            .put("grant_type", "authorization_code")
            .put("iotBrand", code)
            .put("client_id", clientId)
            .put("client_secret", clientSecret)
            .put("redirect_uri", redirectUri)
            .toString()
        val url = URL("$baseUrl/ms-midground-user/api/v1.0/user/auth/get/auth/token")
        val connection = open(url, "POST", body)
        val response = readResponse(connection)
        val data = JSONObject(response).optJSONObject("data")
            ?: throw IllegalStateException("登录返回没有 data")
        val accessToken = data.optString("access_token")
        val refreshToken = data.optString("refresh_token")
        if (accessToken.isEmpty()) throw IllegalStateException("登录返回没有 access_token")
        return accessToken to refreshToken
    }

    private fun open(url: URL, method: String, body: String?): HttpURLConnection {
        val connection = url.openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("X-APP-ID", AuthConfig.APP_ID)
        connection.setRequestProperty("X-DEVICE-ID", AuthConfig.DEVICE_ID)
        connection.setRequestProperty("X-TENANT-ID", AuthConfig.TENANT_ID)
        connection.connectTimeout = 10_000
        connection.readTimeout = 10_000
        if (body != null) {
            connection.doOutput = true
            OutputStreamWriter(connection.outputStream, StandardCharsets.UTF_8).use {
                it.write(body)
            }
        }
        return connection
    }

    private fun readResponse(connection: HttpURLConnection): String {
        val stream = if (connection.responseCode in 200..299) connection.inputStream else connection.errorStream
        val text = BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { it.readText() }
        connection.disconnect()
        return text
    }

    companion object {
        private const val TAG = "AuthRepository"
    }
}
