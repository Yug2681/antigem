package vapp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Voice-call app: dictation (free, native) -> your Anthropic key -> system TTS. No terminal, no agy, no sign-in.
 */
class MainActivity : ComponentActivity() {
    private var tts: TextToSpeech? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val lines = remember { mutableStateOf<List<String>>(emptyList()) }
    private var key by remember { mutableStateOf("") }
    private var model by remember { mutableStateOf(ClaudeClient.DEFAULT_MODEL) }
    private var listening by remember { mutableStateOf(false) }
    private var busy by remember { mutableStateOf(false) }
    private val history = remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }

    private val mic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCall()
        else Toast.makeText(this, "Microphone permission needed", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this) { if (it != TextToSpeech.SUCCESS) lines.value += "TTS unavailable on this device" }
        key = getSharedPreferences("vapp", MODE_PRIVATE).getString("key", "") ?: ""
        DictationService.onResult = ::onTranscript
        setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = key,
                        onValueChange = { key = it; getSharedPreferences("vapp", MODE_PRIVATE).edit().putString("key", it).apply() },
                        label = { Text("Anthropic API key (sk-ant-...)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = model,
                        onValueChange = { model = it },
                        label = { Text("Model") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = {
                            if (listening) { stopCall(); listening = false }
                            else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startCall()
                            else mic.launch(Manifest.permission.RECORD_AUDIO)
                        },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(if (listening) "Stop call" else "Start voice call") }
                    if (listening) Text("Listening... speak now, then tap 'Stop call'")
                    if (busy) Text("Claude is replying...")
                    if (key.isBlank()) Card(Modifier.fillMaxWidth()) { Text("Enter your API key first", Modifier.padding(12.dp)) }
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(lines.value) { Text(it) }
                    }
                    Button(onClick = { lines.value = emptyList(); history.value = emptyList(); tts?.stop() }) { Text("New chat") }
                }
            }
        }
    }

    private fun startCall() {
        listening = true
        startForegroundService(Intent(this, DictationService::class.java))
    }

    private fun stopCall() {
        stopService(Intent(this, DictationService::class.java))
    }

    private fun onTranscript(text: String) {
        if (text.isBlank()) { listening = false; lines.value += "(nothing heard)"; return }
        listening = false
        val userMsg = text
        lines.value += "You: $userMsg"
        scope.launch {
            busy = true
            try {
                val h = history.value
                val out = ClaudeClient.chat(key, model, h + ("user" to userMsg))
                history.value = h + ("user" to userMsg) + ("assistant" to out)
                lines.value += "Claude: ${out.lineSequence().first().take(200)}"
                tts?.speak(out, TextToSpeech.QUEUE_FLUSH, null, "reply")
            } catch (e: Throwable) {
                lines.value += "Error: ${e.message}"
            }
            busy = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        tts?.shutdown()
        scope.cancel()
    }
}
