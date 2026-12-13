package com.jarvis.app

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

private const val SYSTEM = """Você é o Jarvis, um assistente pessoal que roda no celular Android do usuário.
Responda sempre em português do Brasil. Suas respostas são faladas em voz alta numa conversa:
use frases curtas e naturais, sem listas, sem markdown, sem emojis.
Use as ferramentas disponíveis para executar ações no aparelho quando o usuário pedir.
Nunca diga que fez algo se a ferramenta retornou erro.
O usuário pode falar enquanto você ainda está falando; você não é interrompido, e o que ele disse chega depois, possivelmente várias falas juntas numa só mensagem. Responda a todas as partes de forma natural."""

/** Quebra o texto que chega em pedaços em frases completas, para falar cada uma assim que ficar pronta. */
private class SentenceSplitter(private val emit: (String) -> Unit) {
    private val buf = StringBuilder()

    fun feed(delta: String) {
        buf.append(delta)
        while (true) {
            val i = boundary()
            if (i < 0) break
            val s = buf.substring(0, i + 1)
            buf.delete(0, i + 1)
            send(s)
        }
    }

    fun flush() {
        val s = buf.toString()
        buf.clear()
        send(s)
    }

    private fun boundary(): Int {
        for (i in 0 until buf.length) {
            val c = buf[i]
            if (c == '\n' && i > 0) return i
            if ((c == '.' || c == '!' || c == '?') && i >= 15 && i + 1 < buf.length && buf[i + 1].isWhitespace()) return i
        }
        return -1
    }

    private fun send(raw: String) {
        val s = raw.replace(Regex("[*#_`]"), "").trim()
        if (s.isNotEmpty()) emit(s)
    }
}

/** Núcleo do assistente: histórico + laço modelo → ferramenta → modelo, com frases emitidas em streaming. */
class Agent(private val ctx: Context) {
    private val llm = LlmClient()
    private val tools = Tools(ctx)
    private val history = JSONArray()
    private val mutex = Mutex()

    /** Zera a conversa (usado ao trocar de provedor ou modelo, pois os formatos de histórico diferem). */
    suspend fun reset() = mutex.withLock {
        for (i in history.length() - 1 downTo 0) history.remove(i)
    }

    /**
     * Deve rodar na thread principal (as ferramentas abrem telas).
     * [onSentence] é chamado a cada frase pronta. Se a coroutine for cancelada (interrupção),
     * a rodada inteira é desfeita no histórico.
     */
    suspend fun ask(text: String, onSentence: (String) -> Unit = {}): String = mutex.withLock {
        val provider = Prefs.provider(ctx)
        val key = Prefs.keyFor(ctx, provider)
        if (key.isEmpty()) error("Configure a chave de API de ${provider.label} em Ajustes.")
        val model = Prefs.modelFor(ctx, provider)

        val mark = history.length()
        history.put(JSONObject().put("role", "user").put("content", text))
        try {
            val reply = StringBuilder()
            for (step in 0 until 6) {
                val splitter = SentenceSplitter { s ->
                    reply.append(s).append(' ')
                    onSentence(s)
                }
                val r = llm.stream(provider, key, model, SYSTEM, history, tools.definitions()) { splitter.feed(it) }
                splitter.flush()

                val content = r.getJSONArray("content")
                if (content.length() == 0) break
                history.put(JSONObject().put("role", "assistant").put("content", content))

                val results = JSONArray()
                for (i in 0 until content.length()) {
                    val b = content.getJSONObject(i)
                    if (b.getString("type") == "tool_use") {
                        results.put(
                            JSONObject()
                                .put("type", "tool_result")
                                .put("tool_use_id", b.getString("id"))
                                .put("content", tools.run(b.getString("name"), b.getJSONObject("input")))
                        )
                    }
                }
                if (results.length() == 0) break
                history.put(JSONObject().put("role", "user").put("content", results))
            }
            reply.toString().trim().ifBlank { "Pronto." }
        } catch (e: Exception) {
            // desfaz a rodada (inclusive em cancelamento) para não deixar tool_use sem resposta no histórico
            for (i in history.length() - 1 downTo mark) history.remove(i)
            throw e
        }
    }
}
