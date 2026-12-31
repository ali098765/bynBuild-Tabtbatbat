package com.motarjama.app.core.network

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Log
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class OfflineTranslationManager(
    private val context: Context
) : TextToSpeech.OnInitListener {

    var onTextMessageReceived: ((String) -> Unit)? = null
    var onSourceTextReceived: ((String) -> Unit)? = null
    var onTurnComplete: (() -> Unit)? = null
    var onStatusChanged: ((String) -> Unit)? = null

    companion object {
        private const val TAG = "OfflineTranslationManager"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val languageIdentifier = LanguageIdentification.getClient()
    private val translators = ConcurrentHashMap<String, Translator>()
    private val readyModels = ConcurrentHashMap<String, Boolean>()

    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var isTtsReady = false

    private var isRunning = false
    private var dubbingMode: String = "HYBRID"
    private var lastPartialTranslated: String = ""
    private var lastSourcePartial: String = ""
    private var lastPartialTranslateTime = 0L

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            isTtsReady = true
            tts?.language = Locale("ar")
            Log.d(TAG, "Android TTS initialized for Offline Arabic output")
        } else {
            Log.e(TAG, "Android TTS init failed: $status")
        }
    }

    fun start(dubbingMode: String = "HYBRID") {
        this.dubbingMode = dubbingMode
        isRunning = true

        if (dubbingMode != "SUBTITLE_ONLY" && tts == null) {
            tts = TextToSpeech(context.applicationContext, this)
        }

        // Pre-warm English -> Arabic model download on first run (non-blocking)
        getOrCreateTranslator(TranslateLanguage.ENGLISH)

        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onStatusChanged?.invoke("Offline Error: SpeechRecognizer unavailable")
                return@post
            }
            onStatusChanged?.invoke("Offline Ready (Auto → Arabic)")
            initAndStartListening()
        }
    }

    private fun initAndStartListening() {
        if (!isRunning) return

        try {
            speechRecognizer?.destroy()
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context.applicationContext).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}

                    override fun onError(error: Int) {
                        if (isRunning) {
                            mainHandler.postDelayed({ initAndStartListening() }, 250)
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = matches?.firstOrNull()?.trim().orEmpty()
                        if (text.isNotEmpty()) {
                            translateAndEmit(text, isFinal = true)
                        }
                        lastSourcePartial = ""
                        lastPartialTranslated = ""
                        if (isRunning) {
                            mainHandler.postDelayed({ initAndStartListening() }, 100)
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val partial = matches?.firstOrNull()?.trim().orEmpty()
                        val now = System.currentTimeMillis()
                        if (partial.isNotEmpty() && partial != lastSourcePartial && (now - lastPartialTranslateTime) >= 180L) {
                            lastSourcePartial = partial
                            lastPartialTranslateTime = now
                            translateAndEmit(partial, isFinal = false)
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            speechRecognizer?.startListening(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start offline SpeechRecognizer", e)
            onStatusChanged?.invoke("Offline Error: ${e.message}")
        }
    }

    private fun translateAndEmit(text: String, isFinal: Boolean) {
        languageIdentifier.identifyLanguage(text)
            .addOnSuccessListener { langTag ->
                val detected = if (langTag == "und") TranslateLanguage.ENGLISH else (TranslateLanguage.fromLanguageTag(langTag) ?: TranslateLanguage.ENGLISH)
                if (detected == TranslateLanguage.ARABIC) {
                    emitArabic(text, isFinal)
                    return@addOnSuccessListener
                }
                val translator = getOrCreateTranslator(detected)
                if (readyModels[detected] == true) {
                    translator.translate(text)
                        .addOnSuccessListener { arabic ->
                            emitArabic(arabic, isFinal)
                        }
                        .addOnFailureListener { e ->
                            Log.e(TAG, "ML Kit translate error ($detected -> ar)", e)
                        }
                }
            }
            .addOnFailureListener {
                // Fallback to English -> Arabic
                val translator = getOrCreateTranslator(TranslateLanguage.ENGLISH)
                if (readyModels[TranslateLanguage.ENGLISH] == true) {
                    translator.translate(text)
                        .addOnSuccessListener { arabic -> emitArabic(arabic, isFinal) }
                }
            }
    }

    private fun emitArabic(arabicText: String, isFinal: Boolean) {
        val clean = arabicText.trim()
        if (clean.isEmpty()) return

        if (isFinal) {
            onTextMessageReceived?.invoke("$clean ")
            onTurnComplete?.invoke()
            if (dubbingMode != "SUBTITLE_ONLY" && isTtsReady) {
                tts?.speak(clean, TextToSpeech.QUEUE_ADD, null, "offline_${System.currentTimeMillis()}")
            }
        } else {
            // Stream only new delta words so the overlay updates fast without waiting for end of sentence
            val delta = if (clean.startsWith(lastPartialTranslated)) {
                clean.removePrefix(lastPartialTranslated)
            } else {
                " $clean"
            }
            if (delta.isNotEmpty()) {
                onTextMessageReceived?.invoke(delta)
                lastPartialTranslated = clean
            }
        }
    }

    private fun getOrCreateTranslator(sourceLang: String): Translator {
        return translators.getOrPut(sourceLang) {
            val options = TranslatorOptions.Builder()
                .setSourceLanguage(sourceLang)
                .setTargetLanguage(TranslateLanguage.ARABIC)
                .build()
            val translator = Translation.getClient(options)
            readyModels[sourceLang] = false
            val conditions = DownloadConditions.Builder().build()
            translator.downloadModelIfNeeded(conditions)
                .addOnSuccessListener {
                    readyModels[sourceLang] = true
                    Log.d(TAG, "ML Kit offline model ready: $sourceLang -> ar")
                }
                .addOnFailureListener { e ->
                    Log.e(TAG, "ML Kit model download failed for $sourceLang", e)
                }
            translator
        }
    }

    fun disconnect() {
        isRunning = false
        mainHandler.post {
            try {
                speechRecognizer?.stopListening()
                speechRecognizer?.destroy()
            } catch (_: Exception) {}
            speechRecognizer = null
        }
        tts?.stop()
        tts?.shutdown()
        tts = null
        isTtsReady = false
        translators.values.forEach { it.close() }
        translators.clear()
        readyModels.clear()
        languageIdentifier.close()
        onStatusChanged?.invoke("Disconnected")
    }
}
