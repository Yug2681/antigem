package vapp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.os.Bundle

/**
 * Foreground mic service: keeps the native Android STT alive while the user speaks
 * (free dictation, no key). Results go to [onResult].
 */
class DictationService : Service() {
    private var speech: SpeechRecognizer? = null

    companion object {
        const val ACTION_START = "vapp.START"
        private const val CHAN = "dict"
        private const val ID = 42
        /** Set by the UI before start; called with the final transcript (empty string on error). */
        @JvmStatic
        var onResult: ((String) -> Unit)? = null
    }

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHAN, "Voice Call", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(
            ID,
            Notification.Builder(this, CHAN)
                .setContentTitle("Voice Call: listening...")
                .setSmallIcon(android.R.drawable.ic_lock_voice_comms)
                .build()
        )
        startSpeech()
        return START_NOT_STICKY
    }

    private fun startSpeech() {
        speech = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    onResult?.invoke("")
                    stopSelf()
                }
                override fun onResults(results: Bundle?) {
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
                    onResult?.invoke(text)
                    stopSelf()
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            })
        }
    }

    override fun onDestroy() {
        speech?.destroy()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
