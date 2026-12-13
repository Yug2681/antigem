package vapp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Direct Anthropic Messages API with the user's own raw key: no agy hub, no quota. */
object ClaudeClient {
    const val VERSION = "2023-06-01"
    const val DEFAULT_MODEL = "claude-sonnet-5-5"
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()
    private val json = "application/json".toMediaType()

    suspend fun chat(key: String, model: String, history: List<Pair<String, String>>): String =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("model", model)
                .put("max_tokens", 1024)
                .put("system", "You are a voice assistant on a phone. Keep replies short and conversational; they are spoken aloud.")
                .put("messages", JSONArray().apply {
                    for ((role, text) in history) put(JSONObject().put("role", role).put("content", text))
                })
                .toString()
            val req = Request.Builder()
                .url("https://api.anthropic.com/v1/messages")
                .header("x-api-key", key)
                .header("anthropic-version", VERSION)
                .post(body.toRequestBody(json))
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string() ?: ""
                if (!resp.isSuccessful) error("API ${resp.code}: ${JSONObject(text).optString("message", text).take(300)}")
                val out = StringBuilder()
                for (block in JSONObject(text).getJSONArray("content")) {
                    if (block.getString("type") == "text") out.append(block.getString("text"))
                }
                out.toString().ifBlank { "(empty reply)" }
            }
        }
}
