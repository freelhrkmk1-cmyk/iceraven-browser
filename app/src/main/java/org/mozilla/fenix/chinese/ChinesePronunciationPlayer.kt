/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.chinese

import android.content.Context
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Pronounces Chinese text with the device's Android text-to-speech engine.
 *
 * Follows the same pattern as the listen-to-page feature's
 * `AndroidTtsSpeechSynthesizer`: the engine binds asynchronously, so the
 * first request waits for the init callback instead of failing. Unlike
 * listen-to-page, which synthesizes whole articles to files, this speaks
 * single words directly (`speak`), which is all a dictionary lookup needs.
 *
 * The engine is created lazily on the first [speak] call — never at app
 * startup — and [speak] returns false when the device has no Mandarin voice
 * installed, so the UI can say so instead of staying silent.
 */
class ChinesePronunciationPlayer(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val started = CompletableDeferred<Int>()
    private val tts = lazy {
        TextToSpeech(appContext) { status -> started.complete(status) }
    }

    /**
     * Speaks [text] in Mandarin. Returns true when the utterance was queued,
     * false when the engine failed to start or has no usable Mandarin voice.
     */
    suspend fun speak(text: String): Boolean = withContext(Dispatchers.Main) {
        val engine = tts.value
        if (started.await() != TextToSpeech.SUCCESS) {
            Log.w(TAG, "TextToSpeech failed to start")
            return@withContext false
        }
        val availability = engine.setLanguage(Locale.forLanguageTag(MANDARIN_TAG))
        if (availability == TextToSpeech.LANG_MISSING_DATA ||
            availability == TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            Log.w(TAG, "No Mandarin TTS voice available (status=$availability)")
            return@withContext false
        }
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString())
        true
    }

    /** Releases the engine. Call from the owning component's teardown. */
    fun shutdown() {
        if (tts.isInitialized()) {
            tts.value.stop()
            tts.value.shutdown()
        }
    }

    companion object {
        private const val TAG = "ChinesePronunciation"
        private const val MANDARIN_TAG = "zh-CN"
    }
}
