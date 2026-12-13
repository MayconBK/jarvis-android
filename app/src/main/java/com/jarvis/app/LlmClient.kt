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
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Cliente de IA com streaming (SSE) e tool use para vários provedores.
 * O histórico é sempre guardado no formato de blocos da Anthropic; para os demais provedores
 * ele é convertido para o formato "chat completions" a cada chamada.
 */
class LlmClient {
    private val http = OkHttpClient.Builder()
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    /**
     * Faz uma rodada em streaming. [onText] recebe cada pedaço de texto assim que chega.
     * Retorna {"content": [...], "stop_reason": "..."} com blocos no formato Anthropic (text / tool_use).
     * A coroutine pode ser cancelada a qualquer momento (checado a cada linha recebida).
     */
    suspend fun stream(
        provider: Provider,
        apiKey: String,
        model: String,
        system: String,
        history: JSONArray,
        tools: JSONArray,
        onText: (String) -> Unit,
    ): JSONObject =
        if (provider.isAnthropic) streamAnthropic(provider, apiKey, model, system, history, tools, onText)
        else streamOpenAi(provider, apiKey, model, system, history, tools, onText)

    /** Lista os modelos de chat que a chave consegue usar, direto da API do provedor. */
    suspend fun listModels(provider: Provider, apiKey: String): List<String> = withContext(Dispatchers.IO) {
        val b = Request.Builder()
        if (provider.isAnthropic) {
            b.url("${provider.baseUrl}/models?limit=100")
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
        } else {
            b.url("${provider.baseUrl}/models").header("Authorization", "Bearer $apiKey")
        }
        http.newCall(b.build()).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (!r.isSuccessful) error("API ${r.code}: ${text.take(200)}")
            val data = JSONObject(text).getJSONArray("data")
            val ids = (0 until data.length()).map { data.getJSONObject(it).getString("id").removePrefix("models/") }
            var result = ids.filter { !NOT_CHAT.containsMatchIn(it.lowercase()) }
            if (provider == Provider.GEMINI) result = result.filter { it.startsWith("gemini") }
            if (provider.isAnthropic) result else result.sortedDescending()
        }
    }

    // ---------------- Anthropic ----------------

    private suspend fun streamAnthropic(
        provider: Provider, apiKey: String, model: String, system: String,
        history: JSONArray, tools: JSONArray, onText: (String) -> Unit,
    ): JSONObject = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 1024)
            .put("stream", true)
            .put("system", system)
            .put("messages", history)
            .put("tools", tools)
            .toString()
            .toRequestBody("application/json".toMediaType())

        val req = Request.Builder()
            .url("${provider.baseUrl}/messages")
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
                    "message_delta" -> {
                        val d = ev.getJSONObject("delta")
                        if (!d.isNull("stop_reason")) stopReason = d.getString("stop_reason")
                    }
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

    // ---------------- OpenAI, Gemini, Grok, OpenRouter (chat completions) ----------------

    private class Call {
        var id = ""
        var name = ""
        val args = StringBuilder()
        var extra: JSONObject? = null // ex.: "thought signature" do Gemini 3, que precisa ser devolvida
    }

    private suspend fun streamOpenAi(
        provider: Provider, apiKey: String, model: String, system: String,
        history: JSONArray, tools: JSONArray, onText: (String) -> Unit,
    ): JSONObject = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("model", model)
            .put("stream", true)
            .put("messages", toOpenAiMessages(system, history, includeToolName = provider == Provider.GEMINI))
            .put("tools", toOpenAiTools(tools))
            .toString()
            .toRequestBody("application/json".toMediaType())

        val req = Request.Builder()
            .url("${provider.baseUrl}/chat/completions")
            .header("Authorization", "Bearer $apiKey")
            .post(body)
            .build()

        val text = StringBuilder()
        val calls = sortedMapOf<Int, Call>()
        var finish = "stop"

        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("API ${resp.code}: ${resp.body?.string().orEmpty().take(300)}")
            val src = resp.body!!.source()
            while (true) {
                ensureActive()
                val line = src.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val payload = line.removePrefix("data:").trim()
                if (payload == "[DONE]") break
                val ev = JSONObject(payload)
                if (ev.has("error")) error(ev.get("error").toString().take(300))
                val choices = ev.optJSONArray("choices") ?: continue
                if (choices.length() == 0) continue
                val ch = choices.getJSONObject(0)
                if (!ch.isNull("finish_reason") && ch.has("finish_reason")) finish = ch.getString("finish_reason")
                val delta = ch.optJSONObject("delta") ?: continue

                if (delta.has("content") && !delta.isNull("content")) {
                    val t = delta.getString("content")
                    if (t.isNotEmpty()) { text.append(t); onText(t) }
                }
                val tcs = delta.optJSONArray("tool_calls")
                if (tcs != null) {
                    for (k in 0 until tcs.length()) {
                        val tc = tcs.getJSONObject(k)
                        val call = calls.getOrPut(tc.optInt("index", k)) { Call() }
                        if (tc.has("id") && !tc.isNull("id") && tc.getString("id").isNotEmpty()) call.id = tc.getString("id")
                        val fn = tc.optJSONObject("function")
                        if (fn != null) {
                            if (fn.has("name") && !fn.isNull("name") && fn.getString("name").isNotEmpty()) call.name = fn.getString("name")
                            if (fn.has("arguments") && !fn.isNull("arguments")) call.args.append(fn.getString("arguments"))
                        }
                        tc.optJSONObject("extra_content")?.let { call.extra = it }
                    }
                }
            }
        }

        val content = JSONArray()
        if (text.isNotBlank()) content.put(JSONObject().put("type", "text").put("text", text.toString()))
        for (call in calls.values) {
            if (call.name.isEmpty()) continue
            val input = try { JSONObject(call.args.toString().ifBlank { "{}" }) } catch (e: Exception) { JSONObject() }
            val block = JSONObject()
                .put("type", "tool_use")
                .put("id", call.id.ifEmpty { "call_" + UUID.randomUUID().toString().take(8) })
                .put("name", call.name)
                .put("input", input)
            call.extra?.let { block.put("extra_content", it) }
            content.put(block)
        }
        JSONObject().put("content", content).put("stop_reason", finish)
    }

    private fun toOpenAiTools(tools: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until tools.length()) {
            val t = tools.getJSONObject(i)
            val fn = JSONObject().put("name", t.getString("name")).put("description", t.getString("description"))
            val schema = t.getJSONObject("input_schema")
            // ferramentas sem parâmetros: alguns provedores rejeitam "properties" vazio
            if (schema.getJSONObject("properties").length() > 0) {
                val params = JSONObject(schema.toString())
                if (params.optJSONArray("required")?.length() == 0) params.remove("required")
                fn.put("parameters", params)
            }
            out.put(JSONObject().put("type", "function").put("function", fn))
        }
        return out
    }

    private fun toOpenAiMessages(system: String, history: JSONArray, includeToolName: Boolean): JSONArray {
        val out = JSONArray().put(JSONObject().put("role", "system").put("content", system))
        val toolNames = HashMap<String, String>()
        for (i in 0 until history.length()) {
            val m = history.getJSONObject(i)
            val role = m.getString("role")
            val c = m.get("content")
            if (c is String) {
                out.put(JSONObject().put("role", role).put("content", c))
                continue
            }
            val blocks = c as JSONArray
            if (role == "assistant") {
                val text = StringBuilder()
                val calls = JSONArray()
                for (j in 0 until blocks.length()) {
                    val b = blocks.getJSONObject(j)
                    when (b.getString("type")) {
                        "text" -> text.append(b.getString("text"))
                        "tool_use" -> {
                            toolNames[b.getString("id")] = b.getString("name")
                            val call = JSONObject()
                                .put("id", b.getString("id"))
                                .put("type", "function")
                                .put("function", JSONObject().put("name", b.getString("name")).put("arguments", b.getJSONObject("input").toString()))
                            b.optJSONObject("extra_content")?.let { call.put("extra_content", it) }
                            calls.put(call)
                        }
                    }
                }
                val msg = JSONObject().put("role", "assistant")
                msg.put("content", if (text.isEmpty()) JSONObject.NULL else text.toString())
                if (calls.length() > 0) msg.put("tool_calls", calls)
                out.put(msg)
            } else {
                for (j in 0 until blocks.length()) {
                    val b = blocks.getJSONObject(j)
                    if (b.getString("type") != "tool_result") continue
                    val id = b.getString("tool_use_id")
                    val msg = JSONObject().put("role", "tool").put("tool_call_id", id).put("content", b.getString("content"))
                    if (includeToolName) toolNames[id]?.let { msg.put("name", it) }
                    out.put(msg)
                }
            }
        }
        return out
    }

    private companion object {
        val NOT_CHAT = Regex("embed|whisper|tts|dall-e|image|imagen|moderation|audio|realtime|transcribe|davinci|babbage|veo|video|speech|aqa|guard|codex|computer-use")
    }
}
