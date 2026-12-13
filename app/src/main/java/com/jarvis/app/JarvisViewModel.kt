package com.jarvis.app

import android.app.Application
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

data class ChatMsg(val fromUser: Boolean, val text: String)

enum class Mode { IDLE, LOADING, LISTENING, THINKING, SPEAKING }

/**
 * Orquestra a conversa. No modo de voz o microfone fica aberto o tempo todo, mas o Jarvis NÃO é cortado:
 * o que você diz enquanto ele fala vai para uma fila e é respondido depois que ele terminar.
 */
class JarvisViewModel(private val app: Application) : AndroidViewModel(app) {
    private val agent get() = (app as JarvisApp).agent
    private val audioManager = app.getSystemService(AudioManager::class.java)

    val chat = mutableStateListOf<ChatMsg>()
    var mode by mutableStateOf(Mode.IDLE); private set
    var conversing by mutableStateOf(false); private set
    var loadingText by mutableStateOf(""); private set
    var heard by mutableStateOf(""); private set // texto parcial do que você está falando
    var queuedCount by mutableStateOf(0); private set // falas suas aguardando resposta
    var provider by mutableStateOf(Prefs.provider(app)); private set
    val modelLists = mutableStateMapOf<String, List<String>>() // por id do provedor
    var modelsStatus by mutableStateOf(""); private set
    var loadingModels by mutableStateOf(false); private set
    private val llm = LlmClient()

    private var turnJob: Job? = null
    private var assistantOpen = false
    private val pending = mutableListOf<String>()
    private val echoRef = StringBuilder() // o que o Jarvis disse no turno atual/último, para filtrar eco
    private var lastSpeechEnd = 0L

    private val speaker = Speaker(app) {
        lastSpeechEnd = SystemClock.elapsedRealtime()
        afterBusy()
    }

    private val audio = DuplexAudio(
        app,
        onPartial = { p -> viewModelScope.launch { if (conversing) heard = p } },
        onFinal = { t -> viewModelScope.launch { onFinal(t) } },
    )

    init {
        Provider.values().forEach { modelLists[it.id] = Prefs.cachedModels(app, it) }
    }

    fun keyFor(p: Provider) = Prefs.keyFor(app, p)
    fun modelFor(p: Provider) = Prefs.modelFor(app, p)
    fun modelsFor(p: Provider): List<String> = modelLists[p.id] ?: p.fallbackModels

    fun saveSettings(p: Provider, key: String, modelId: String) {
        val changed = p != provider || modelId.trim() != Prefs.modelFor(app, p)
        provider = p
        Prefs.setProvider(app, p)
        Prefs.setKeyFor(app, p, key.trim())
        Prefs.setModelFor(app, p, modelId.trim())
        modelsStatus = ""
        // históricos de provedores/modelos diferentes não se misturam
        if (changed) viewModelScope.launch { agent.reset() }
    }

    /** Busca na API do provedor a lista de modelos disponíveis para a chave informada. */
    fun refreshModels(p: Provider, key: String) {
        viewModelScope.launch {
            loadingModels = true
            modelsStatus = "Buscando modelos…"
            try {
                val list = llm.listModels(p, key.trim())
                if (list.isEmpty()) error("a lista veio vazia")
                modelLists[p.id] = list
                Prefs.setCachedModels(app, p, list)
                modelsStatus = "${list.size} modelos encontrados"
            } catch (e: Exception) {
                modelsStatus = "Não consegui buscar: ${e.message}"
            } finally {
                loadingModels = false
            }
        }
    }

    // ---------- conversa por voz ----------

    /** Exige permissão RECORD_AUDIO já concedida. */
    fun startConversation() {
        if (conversing || mode == Mode.LOADING) return
        viewModelScope.launch {
            mode = Mode.LOADING
            loadingText = "Preparando voz…"
            try {
                val dir = audio.ensureModel { p -> loadingText = "Baixando modelo de voz… $p%" }
                loadingText = "Carregando modelo…"
                configureAudioRouting(true)
                audio.start(dir, viewModelScope)
                conversing = true
                mode = Mode.LISTENING
            } catch (e: Exception) {
                chat.add(ChatMsg(false, "Erro ao iniciar a voz: ${e.message}"))
                configureAudioRouting(false)
                mode = Mode.IDLE
            }
        }
    }

    fun stopConversation() {
        if (!conversing && mode != Mode.LOADING) return
        audio.stop()
        turnJob?.cancel()
        speaker.stop()
        pending.clear()
        queuedCount = 0
        configureAudioRouting(false)
        conversing = false
        heard = ""
        mode = Mode.IDLE
    }

    private fun onFinal(text: String) {
        if (!conversing) return
        heard = ""
        val busy = isBusy()
        // enquanto o Jarvis fala (e logo depois), o microfone pode captar a voz dele: descarta se parecer eco
        if ((busy || SystemClock.elapsedRealtime() - lastSpeechEnd < ECHO_WINDOW_MS) && looksLikeEcho(text)) return
        submit(text)
    }

    /** Fala/texto do usuário: responde já se o Jarvis está livre; senão entra na fila. */
    private fun submit(text: String) {
        if (isBusy()) {
            chat.add(ChatMsg(true, text))
            assistantOpen = false // as próximas frases do Jarvis abrem um balão novo, depois do seu
            pending.add(text)
            queuedCount = pending.size
        } else {
            startTurn(text, speak = conversing, show = true)
        }
    }

    private fun isBusy() = turnJob?.isActive == true || speaker.isSpeaking

    /** Chamado quando o modelo ou a fala terminam: se há falas na fila, responde a todas juntas. */
    private fun afterBusy() {
        if (isBusy()) return
        if (pending.isNotEmpty()) {
            val joined = pending.joinToString(" ")
            pending.clear()
            queuedCount = 0
            startTurn(joined, speak = conversing, show = false)
            return
        }
        mode = if (conversing) Mode.LISTENING else Mode.IDLE
    }

    private fun looksLikeEcho(text: String): Boolean {
        val words = normalize(text)
        if (words.isEmpty()) return true
        if (echoRef.isEmpty()) return false
        val ref = normalize(echoRef.toString()).toSet()
        return words.count { it in ref }.toDouble() / words.size >= ECHO_MATCH
    }

    private fun normalize(s: String): List<String> =
        s.lowercase().replace(Regex("[^\\p{L}\\p{N}\\s]"), " ").split(Regex("\\s+")).filter { it.isNotEmpty() }

    // ---------- turnos (voz ou texto) ----------

    /** Mensagem digitada. Se a conversa por voz estiver ativa, a resposta também é falada. */
    fun send(text: String) {
        val msg = text.trim()
        if (msg.isNotEmpty()) submit(msg)
    }

    private fun startTurn(text: String, speak: Boolean, show: Boolean) {
        if (show) chat.add(ChatMsg(true, text))
        assistantOpen = false
        echoRef.setLength(0)

        val job = viewModelScope.launch {
            mode = Mode.THINKING
            try {
                agent.ask(text) { sentence ->
                    appendAssistant(sentence)
                    echoRef.append(sentence).append(' ')
                    if (speak) {
                        speaker.say(sentence)
                        mode = Mode.SPEAKING
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                chat.add(ChatMsg(false, "Erro: ${e.message}"))
                assistantOpen = false
                if (speak) speaker.say("Tive um problema para responder.")
            }
        }
        turnJob = job
        // roda depois que o job termina de fato (isActive já é false)
        job.invokeOnCompletion { viewModelScope.launch { afterBusy() } }
    }

    private fun appendAssistant(sentence: String) {
        val last = chat.lastOrNull()
        if (assistantOpen && last != null && !last.fromUser) {
            chat[chat.lastIndex] = last.copy(text = last.text + " " + sentence)
        } else {
            chat.add(ChatMsg(false, sentence))
            assistantOpen = true
        }
    }

    // ---------- áudio do sistema ----------

    @Suppress("DEPRECATION")
    private fun configureAudioRouting(on: Boolean) {
        if (on) {
            // modo de comunicação ativa o cancelamento de eco do sistema
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            audioManager.isSpeakerphoneOn = !hasHeadset()
        } else {
            audioManager.isSpeakerphoneOn = false
            audioManager.mode = AudioManager.MODE_NORMAL
        }
    }

    private fun hasHeadset(): Boolean =
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type in setOf(
                AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_USB_HEADSET,
            )
        }

    override fun onCleared() {
        stopConversation()
        audio.release()
        speaker.release()
        super.onCleared()
    }
}

private const val ECHO_WINDOW_MS = 2500L
private const val ECHO_MATCH = 0.6
