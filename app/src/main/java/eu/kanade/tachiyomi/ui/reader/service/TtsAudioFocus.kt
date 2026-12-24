package eu.kanade.tachiyomi.ui.reader.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * Decides what text-to-speech does about audio focus and unplugged headphones. Pure, so the
 * Android side ([TtsAudioFocus]) only carries out the actions it returns.
 */
class TtsAudioFocusPolicy {

    enum class Action { REQUEST_FOCUS, ABANDON_FOCUS, PAUSE, RESUME }

    enum class FocusChange { GAIN, LOSS, LOSS_TRANSIENT }

    private var holdsFocus = false

    /** Speech was paused for a short interruption and comes back when focus does. */
    private var resumeOnGain = false

    private var playing = false

    /** Speech is now playing ([active] and not [paused]), paused, or stopped (not [active]). */
    fun onTtsState(active: Boolean, paused: Boolean): List<Action> {
        val nowPlaying = active && !paused
        val wasPlaying = playing
        playing = nowPlaying
        return when {
            nowPlaying -> {
                val needsFocus = !holdsFocus || resumeOnGain
                resumeOnGain = false
                if (!needsFocus) {
                    emptyList()
                } else {
                    holdsFocus = true
                    listOf(Action.REQUEST_FOCUS)
                }
            }
            // A pause this class asked for: keep the request so the system hands focus back.
            active && resumeOnGain -> emptyList()
            else -> {
                resumeOnGain = false
                if (holdsFocus || wasPlaying) {
                    holdsFocus = false
                    listOf(Action.ABANDON_FOCUS)
                } else {
                    emptyList()
                }
            }
        }
    }

    /** The system refused the focus request (for instance during a call). */
    fun onFocusRefused(): List<Action> {
        // A manual resume during a transient loss can still own the previous request.
        holdsFocus = false
        return if (playing) listOf(Action.ABANDON_FOCUS, Action.PAUSE) else emptyList()
    }

    fun onFocusChange(change: FocusChange): List<Action> = when (change) {
        FocusChange.GAIN -> if (resumeOnGain) {
            resumeOnGain = false
            listOf(Action.RESUME)
        } else {
            emptyList()
        }
        FocusChange.LOSS -> {
            resumeOnGain = false
            holdsFocus = false
            if (playing) listOf(Action.PAUSE, Action.ABANDON_FOCUS) else listOf(Action.ABANDON_FOCUS)
        }
        FocusChange.LOSS_TRANSIENT -> if (playing) {
            resumeOnGain = true
            listOf(Action.PAUSE)
        } else {
            emptyList()
        }
    }

    /**
     * Headphones were unplugged or Bluetooth audio went away. Also drops a pending resume, so an
     * interruption that ends later does not start speech on the speaker.
     */
    fun onBecomingNoisy(): List<Action> {
        val waiting = resumeOnGain
        resumeOnGain = false
        return when {
            playing -> listOf(Action.PAUSE)
            waiting && holdsFocus -> {
                holdsFocus = false
                listOf(Action.ABANDON_FOCUS)
            }
            else -> emptyList()
        }
    }
}

/**
 * Holds audio focus for text-to-speech and listens for unplugged headphones while it does,
 * pausing and resuming speech through [pause] and [resume] as [TtsAudioFocusPolicy] decides.
 * Call [onTtsState] on every speech state change and [release] when the reader goes away.
 */
class TtsAudioFocus(
    private val context: Context,
    private val pause: () -> Unit,
    private val resume: () -> Unit,
) {
    private val policy = TtsAudioFocusPolicy()
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var noisyRegistered = false

    private val request: AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        // Speech under a navigation prompt is hard to follow; pause instead of ducking.
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener(
            { change ->
                val mapped = when (change) {
                    AudioManager.AUDIOFOCUS_GAIN -> TtsAudioFocusPolicy.FocusChange.GAIN
                    AudioManager.AUDIOFOCUS_LOSS -> TtsAudioFocusPolicy.FocusChange.LOSS
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK,
                    -> TtsAudioFocusPolicy.FocusChange.LOSS_TRANSIENT
                    else -> null
                }
                if (mapped != null) apply(policy.onFocusChange(mapped))
            },
            mainHandler,
        )
        .build()

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) apply(policy.onBecomingNoisy())
        }
    }

    fun onTtsState(active: Boolean, paused: Boolean) = apply(policy.onTtsState(active, paused))

    fun release() {
        apply(policy.onTtsState(active = false, paused = false))
        abandon()
    }

    private fun apply(actions: List<TtsAudioFocusPolicy.Action>): Boolean {
        for (action in actions) {
            when (action) {
                TtsAudioFocusPolicy.Action.REQUEST_FOCUS -> {
                    if (audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_FAILED) {
                        apply(policy.onFocusRefused())
                        return false
                    }
                    registerNoisy()
                }
                TtsAudioFocusPolicy.Action.ABANDON_FOCUS -> abandon()
                TtsAudioFocusPolicy.Action.PAUSE -> pause()
                TtsAudioFocusPolicy.Action.RESUME -> resume()
            }
        }
        return true
    }

    private fun abandon() {
        audioManager.abandonAudioFocusRequest(request)
        if (noisyRegistered) {
            context.unregisterReceiver(noisyReceiver)
            noisyRegistered = false
        }
    }

    private fun registerNoisy() {
        if (noisyRegistered) return
        ContextCompat.registerReceiver(
            context,
            noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            // System broadcasts still reach a receiver that is not exported.
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        noisyRegistered = true
    }
}
