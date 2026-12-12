package com.jarvis.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Cliente da API de Mensagens da Anthropic com streaming (SSE) e tool use. */
class LlmClient {
    private val http = OkHttpClient.Builder()
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    /**
     * Faz uma rodada em streaming. [onText] recebe cada pedaço de texto assim que chega.
     * Retorna {"content": [...], "stop_reason": "..."} com os blocos já montados.
     * A coroutine pode ser cancelada a qualquer momento (checado a cada linha recebida).
     */
    suspend fun stream(
        apiKey: String,
        model: String,
        system: String,
        messages: JSONArray,
        tools: JSONArray,
        onText: (String) -> Unit,
    ): JSONObject = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 1024)
            .put("stream", true)
            .put("system", system)
            .put("messages", messages)
            .put("tools", tools)
            .toString()
            .toRequestBody("application/json".toMediaType())

        val req = Request.Builder()
            .url("https://api.anthropic.com/v1/messages")
            .header("x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01")
            .post(body)
            .build()

        val blocks = sortedMapOf<Int, JSONObject>()
        val jsonBuf = mutableMapOf<Int, StringBuilder>()
        var stopReason = "end_turn"

        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("API ${resp.code}: ${resp.body?.string().orEmpty().take(300)}")
            val src = resp.body!!.source()
            while (true) {
                ensureActive()
                val line = src.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val ev = JSONObject(line.removePrefix("data:").trim())
                when (ev.getString("type")) {
                    "content_block_start" -> {
                        val i = ev.getInt("index")
                        val cb = ev.getJSONObject("content_block")
                        if (cb.getString("type") == "text") cb.put("text", "")
                        blocks[i] = cb
                        jsonBuf[i] = StringBuilder()
                    }
                    "content_block_delta" -> {
                        val i = ev.getInt("index")
                        val d = ev.getJSONObject("delta")
                        when (d.getString("type")) {
                            "text_delta" -> {
                                val t = d.getString("text")
                                val cb = blocks.getValue(i)
                                cb.put("text", cb.getString("text") + t)
                                onText(t)
                            }
                            "input_json_delta" -> jsonBuf.getValue(i).append(d.getString("partial_json"))
                        }
                    }
                    "content_block_stop" -> {
                        val i = ev.getInt("index")
                        val cb = blocks.getValue(i)
                        if (cb.getString("type") == "tool_use") {
                            cb.put("input", JSONObject(jsonBuf.getValue(i).toString().ifBlank { "{}" }))
                        }
                    }
                    "message_delta" -> stopReason = ev.getJSONObject("delta").optString("stop_reason", stopReason)
                    "error" -> error(ev.toString().take(300))
                }
            }
        }

        val content = JSONArray()
        for (cb in blocks.values) {
            // a API rejeita blocos de texto vazios no histórico
            if (cb.getString("type") == "text" && cb.getString("text").isBlank()) continue
            content.put(cb)
        }
        JSONObject().put("content", content).put("stop_reason", stopReason)
    }
}
