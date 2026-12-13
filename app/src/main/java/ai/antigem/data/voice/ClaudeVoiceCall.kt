package ai.antigem.data.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.domain.model.ChatMessage
import ai.antigem.data.audio.SpeechTranscriber
import ai.antigem.domain.model.MessageRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

/**
 * A live voice call with a Claude chat: mic via the existing Claude STT dictation bridge (the CLI sign-in or
 * ANTHROPIC_API_KEY), replies spoken back with the system TextToSpeech service (free, no extra key), so a voice
 * call works with your own Claude key instead of the agy hub's quota.
 *
 * Reuses:
 * - `SpeechTranscriber` (`ClaudeVoiceTranscriber`) for "your words"
 * - `AgentChatBackend.sendMessage` + `messages` stream for the agent's reply
 * - Android `TextToSpeech` for agent-speak-back (system service, no new key)
 *
 * Not reused from `AgyVoiceCall`: its 24kHz AudioRecord/AudioTrack pipeline (the agy hub pre-voices replies;
 * here TTS does that locally).
 */
object ClaudeVoiceCall {
    enum class Phase { IDLE, LIVE, ENDING, FAILED }

    data class State(
        val phase: Phase = Phase.IDLE,
        val title: String = "",
        val statusText: String = "",
        val agentSpeaking: Boolean = false,
        val userSpeaking: Boolean = false,
        /** The recent spoken lines (newest last). */
        val lines: List<String> = emptyList()
    ) {
        val active get() = phase != Phase.IDLE
        val inCall get() = phase == Phase.LIVE
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var transcriber: SpeechTranscriber? = null
    @Volatile private var backend: AgentChatBackend? = null
    @Volatile private var watchJob: Job? = null
    @Volatile private var lastSpokenAssistantId: String? = null
    @Volatile private var startedFor: LifecycleOwner? = null
    @Volatile private var failMsg: String? = null

    private val obs = object : LifecycleEventObserver {
        override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
            if (event == Lifecycle.Event.ON_DESTROY) end()
        }
    }

    /**
     * Starts the call. [claudeBackend] and [claudeTranscriber] are the app's Claude agent and dictation
     * (already built with the user's key / CLI sign-in). [owner] is used to auto-end the call when the
     * surrounding screen is destroyed.
     */
    fun start(
        context: Context,
        title: String,
        claudeBackend: AgentChatBackend,
        claudeTranscriber: SpeechTranscriber,
        owner: LifecycleOwner
    ) {
        if (state.value.inCall) return
        teardown()
        backend = claudeBackend
        transcriber = claudeTranscriber
        startedFor = owner
        owner.lifecycle.addObserver(obs)
        failMsg = null
        lastSpokenAssistantId = lastAssistantId(claudeBackend)
        _state.update {
            it.copy(phase = Phase.LIVE, title = title, statusText = "Claude voice call", lines = emptyList())
        }
        initTts(context.applicationContext)
        claudeTranscriber.startTranscriptionSession(
            scope = scope,
            onPartialText = { _state.update { s -> s.copy(userSpeaking = true) } },
            onFinalText = ::onFinalUtterance,
            onError = { msg -> fail("Dictation: $msg") }
        )
        watchJob = scope.launch {
            claudeBackend.messages.collect { msgs ->
                val last = lastAssistant(msgs) ?: return@collect
                if (last.id == lastSpokenAssistantId) return@collect
                lastSpokenAssistantId = last.id
                appendLine("Claude", last.content)
                speak(last.content)
            }
        }
    }

    fun end() {
        if (_state.value.phase == Phase.ENDING || _state.value.phase == Phase.IDLE) return
        _state.update { it.copy(phase = Phase.ENDING) }
        teardown()
        _state.update { it.copy(phase = Phase.IDLE, agentSpeaking = false, userSpeaking = false, statusText = "") }
    }

    fun cancel() = end()

    private fun onFinalUtterance(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        appendLine("You", t)
        _state.update { it.copy(userSpeaking = false) }
        backend?.sendMessage(t)
    }

    private fun speak(text: String) {
        val tts = tts
        if (tts == null) return
        _state.update { it.copy(agentSpeaking = true) }
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "claude-call")
    }

    private fun initTts(app: Context) {
        if (tts != null) return
        tts = TextToSpeech(app) { status ->
            if (status != TextToSpeech.SUCCESS) {
                fail("System TTS unavailable (status=$status)")
            } else {
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        _state.update { it.copy(agentSpeaking = false) }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        _state.update { it.copy(agentSpeaking = false) }
                    }
                })
            }
        }
    }

    private fun fail(msg: String) {
        failMsg = msg
        _state.update { it.copy(phase = Phase.FAILED, statusText = msg) }
    }

    private fun lastAssistant(msgs: List<ChatMessage>): ChatMessage? =
        msgs.lastOrNull { it.role == MessageRole.ASSISTANT && !it.isStreaming && it.content.isNotBlank() }

    private fun lastAssistantId(b: AgentChatBackend): String? = lastAssistant(b.messages.value)?.id

    private fun appendLine(role: String, text: String) {
        _state.update { s ->
            val line = "$role: ${text.lineSequence().first().take(200)}"
            s.copy(lines = (s.lines + line).takeLast(60))
        }
    }

    private fun teardown() {
        startedFor?.lifecycle?.removeObserver(obs)
        startedFor = null
        watchJob?.cancel(); watchJob = null
        transcriber?.cancelTranscriptionSession()
        transcriber = null
        val t = tts
        tts = null
        if (t != null) {
            t.stop()
            t.shutdown()
        }
        lastSpokenAssistantId = null
        backend = null
    }
}
