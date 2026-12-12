package com.jarvis.app

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.util.zip.ZipInputStream

/**
 * Microfone sempre aberto + reconhecimento de fala offline em streaming (Vosk).
 * Entrega o texto parcial enquanto você fala ([onPartial]) e a frase final quando você para ([onFinal]).
 * Ambos os callbacks são chamados fora da thread principal.
 * O áudio usa a fonte VOICE_COMMUNICATION + cancelador de eco, para o microfone não ouvir a própria voz do Jarvis.
 */
class DuplexAudio(
    private val ctx: Context,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
) {
    private var job: Job? = null
    private var model: Model? = null

    /** Baixa e descompacta o modelo de voz em português na primeira vez (~40 MB). */
    suspend fun ensureModel(onProgress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        val root = File(ctx.filesDir, "vosk")
        val dir = File(root, MODEL_NAME)
        if (File(dir, "am").exists()) return@withContext dir

        root.mkdirs()
        val zip = File(ctx.cacheDir, "vosk-model.zip")
        OkHttpClient().newCall(Request.Builder().url(MODEL_URL).build()).execute().use { r ->
            if (!r.isSuccessful) error("download do modelo falhou: ${r.code}")
            val body = r.body!!
            val total = body.contentLength()
            var done = 0L
            body.byteStream().use { input ->
                zip.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) onProgress((done * 100 / total).toInt())
                    }
                }
            }
        }
        ZipInputStream(zip.inputStream()).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                val f = File(root, e.name)
                // evita "zip slip" (entrada tentando escapar da pasta)
                if (!f.canonicalPath.startsWith(root.canonicalPath + File.separator)) error("zip inseguro")
                if (e.isDirectory) f.mkdirs() else {
                    f.parentFile?.mkdirs()
                    f.outputStream().use { zin.copyTo(it) }
                }
                e = zin.nextEntry
            }
        }
        zip.delete()
        dir
    }

    /** Exige permissão RECORD_AUDIO já concedida. */
    fun start(modelDir: File, scope: CoroutineScope) {
        stop()
        job = scope.launch(Dispatchers.IO) {
            val m = model ?: Model(modelDir.absolutePath).also { model = it }
            val recognizer = Recognizer(m, SAMPLE_RATE.toFloat())
            val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            @Suppress("MissingPermission")
            val rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 4
            )
            val aec = if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.also { it.enabled = true } else null
            val ns = if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.also { it.enabled = true } else null
            try {
                rec.startRecording()
                val buf = ByteArray(4096)
                var lastPartial = ""
                while (isActive) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    if (recognizer.acceptWaveForm(buf, n)) {
                        lastPartial = ""
                        val text = JSONObject(recognizer.result).optString("text")
                        if (text.isNotBlank()) onFinal(text)
                    } else {
                        val p = JSONObject(recognizer.partialResult).optString("partial")
                        if (p.isNotBlank() && p != lastPartial) { lastPartial = p; onPartial(p) }
                    }
                }
            } finally {
                runCatching { rec.stop() }
                rec.release()
                aec?.release(); ns?.release()
                recognizer.close()
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    fun release() {
        stop()
        model?.close()
        model = null
    }

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val MODEL_NAME = "vosk-model-small-pt-0.3"
        private const val MODEL_URL = "https://alphacephei.com/vosk/models/$MODEL_NAME.zip"
    }
}
