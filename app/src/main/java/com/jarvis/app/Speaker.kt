package com.jarvis.app

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * Fala frases em fila (QUEUE_ADD) e permite cortar tudo na hora (barge-in).
 * Tudo aqui deve ser usado na thread principal.
 * [spoken] guarda o que foi falado até o fim, para dizer ao modelo onde ele foi interrompido.
 */
class Speaker(ctx: Context, private val onDrained: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val queued = HashMap<String, String>()
    private var counter = 0
    private var tts: TextToSpeech? = null

    val spoken = StringBuilder()
    val isSpeaking: Boolean get() = queued.isNotEmpty()

    init {
        tts = TextToSpeech(ctx) { status ->
            val t = tts ?: return@TextToSpeech
            if (status != TextToSpeech.SUCCESS) return@TextToSpeech
            t.language = Locale("pt", "BR")
            // usage de comunicação: o sistema usa a saída como referência para o cancelamento de eco do microfone
            t.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) { finish(utteranceId) }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) { finish(utteranceId) }
            })
        }
    }

    private fun finish(id: String?) {
        main.post {
            val text = queued.remove(id ?: return@post) ?: return@post // ignora callbacks de falas já cortadas
            spoken.append(text).append(' ')
            if (queued.isEmpty()) onDrained()
        }
    }

    fun say(sentence: String) {
        val id = "u${counter++}"
        queued[id] = sentence
        tts?.speak(sentence, TextToSpeech.QUEUE_ADD, null, id)
    }

    /** Corta a fala imediatamente e descarta a fila. */
    fun stop() {
        queued.clear()
        tts?.stop()
    }

    fun resetSpoken() = spoken.setLength(0)

    fun release() {
        stop()
        tts?.shutdown()
        tts = null
    }
}
