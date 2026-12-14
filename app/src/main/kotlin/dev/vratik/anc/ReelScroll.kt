package dev.vratik.anc

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Path
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import dev.vratik.anc.proto.AncMode
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Case dial -> reel remote, while a short-video app is on screen and "scroll mode" is on.
 *
 * Scroll mode is switched by press-and-hold on the dial (set to "noise control" on the buds:
 * the buds tell us ANC changed, we flip the mode and put ANC back). While it is on:
 *   rotate        -> next / previous reel; the media volume is held where it was
 *   single press  -> next      (dial set to "skip forward")
 *   double press  -> previous  (dial set to "skip back")
 *   triple press  -> like      (dial set to "play/pause")
 * While it is off the dial does its normal job. The phone's own volume buttons always work.
 */
class ReelScrollService : AccessibilityService() {
    private lateinit var audio: AudioManager
    private val main = Handler(Looper.getMainLooper())
    private var app = ""
    private var inReelApp = false
    private var scroll = false
    private var base = -1          // media volume held while scroll mode is on
    private var lastSwipe = 0L
    private var lastPhoneKey = 0L
    private var session: MediaSession? = null

    private val volume = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (!scroll || i.getIntExtra(EXTRA_STREAM, -1) != AudioManager.STREAM_MUSIC) return
            val now = i.getIntExtra(EXTRA_VALUE, -1)
            if (now < 0 || base < 0 || now == base) return
            // Phone buttons or a dragged slider are a real volume change: follow it.
            if (SystemClock.uptimeMillis() - lastPhoneKey < 400 || kotlin.math.abs(now - base) > 3) {
                base = now
                return
            }
            // A dial click. Back to the held level (never louder than it was), then scroll.
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, base, 0)
            swipe(next = now > base)
        }
    }

    private fun setScroll(on: Boolean) {
        if (on == scroll) return
        scroll = on
        active.value = on
        if (on) {
            base = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            grabKeys()
        } else {
            releaseKeys()
        }
        Toast.makeText(this, if (on) "Dial: scroll" else "Dial: volume", Toast.LENGTH_SHORT).show()
        AppLog.d("reel scroll mode ${if (on) "ON (volume held at $base)" else "OFF"} in $app")
    }

    // ---- dial presses arrive as media keys; we take them only while scroll mode is on ----

    private fun grabKeys() {
        if (session != null) return
        session = MediaSession(this, "reel-scroll").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(intent: Intent): Boolean {
                    val e: KeyEvent = (if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    }) ?: return false
                    if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) onDialKey(e.keyCode)
                    return true
                }
            })
            setPlaybackState(
                PlaybackState.Builder()
                    .setActions(
                        PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                            PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS
                    )
                    .setState(PlaybackState.STATE_PLAYING, 0L, 1f)
                    .build()
            )
            isActive = true
        }
        playSilence()
    }

    private fun releaseKeys() {
        session?.run { isActive = false; release() }
        session = null
    }

    /** Android sends media keys to the app that played sound last and has a session. Be that app. */
    private fun playSilence() = runCatching {
        val samples = ShortArray(8820) // 0.2 s of nothing
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
            )
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(44100)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
            )
            .setBufferSizeInBytes(samples.size * 2)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        track.write(samples, 0, samples.size)
        track.play()
        main.postDelayed({ runCatching { track.release() } }, 800)
    }

    private fun onDialKey(code: Int) {
        AppLog.d("reel scroll key ${KeyEvent.keyCodeToString(code)}")
        when (code) {
            KeyEvent.KEYCODE_MEDIA_NEXT -> swipe(next = true)
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> swipe(next = false)
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> like()
        }
    }

    // ---- gestures ----

    private fun swipe(next: Boolean) {
        val t = SystemClock.uptimeMillis()
        if (t - lastSwipe < GAP_MS) return
        lastSwipe = t
        val m = resources.displayMetrics
        val x = m.widthPixels / 2f
        val from = m.heightPixels * (if (next) 0.70f else 0.30f)
        val to = m.heightPixels * (if (next) 0.30f else 0.70f)
        val path = Path().apply { moveTo(x, from); lineTo(x, to) }
        val ok = dispatchGesture(
            GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 120)).build(), null, null
        )
        AppLog.d("reel scroll ${if (next) "next" else "previous"} in $app${if (ok) "" else " (gesture refused)"}")
    }

    /** Double-tap the middle of the screen. In Instagram / TikTok that likes and never un-likes. */
    private fun like() {
        val m = resources.displayMetrics
        val x = m.widthPixels / 2f
        val y = m.heightPixels * 0.45f
        fun tap(at: Long) = GestureDescription.StrokeDescription(Path().apply { moveTo(x, y); lineTo(x, y) }, at, 40)
        val ok = dispatchGesture(GestureDescription.Builder().addStroke(tap(0)).addStroke(tap(140)).build(), null, null)
        AppLog.d("reel scroll like in $app${if (ok) "" else " (gesture refused)"}")
    }

    // ---- service wiring ----

    override fun onServiceConnected() {
        audio = getSystemService(AudioManager::class.java)
        val filter = IntentFilter(ACTION)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(volume, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(volume, filter)
        // Press-and-hold on the dial = "noise control" on the buds = our mode switch.
        Buds.onDeviceAnc = { before -> main.post { onHold(before) } }
        running.value = true
        AppLog.d("reel scroll service on")
    }

    private fun onHold(before: AncMode?) {
        if (!inReelApp || !enabled(this)) return
        setScroll(!scroll)
        // The hold also changed noise control on the buds; put it back.
        if (before?.wire != null) main.postDelayed({ Buds.setAnc(before) }, 300)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = rootInActiveWindow?.packageName?.toString() ?: return
        if (pkg == app || pkg == "com.android.systemui") return // shade / volume panel are not "leaving"
        app = pkg
        inReelApp = pkg in APPS
        setScroll(inReelApp && enabled(this) && auto(this))
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            lastPhoneKey = SystemClock.uptimeMillis()
        }
        return false // never swallow the key
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        Buds.onDeviceAnc = null
        runCatching { unregisterReceiver(volume) }
        releaseKeys()
        scroll = false
        active.value = false
        running.value = false
        super.onDestroy()
    }

    companion object {
        // Hidden but stable AudioManager broadcast for "a stream's volume changed".
        private const val ACTION = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_STREAM = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val EXTRA_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
        private const val GAP_MS = 250L

        /** Apps where the dial can become a reel remote. */
        val APPS = setOf(
            "com.instagram.android",
            "com.zhiliaoapp.musically", // TikTok
            "com.ss.android.ugc.trill", // TikTok (some regions)
        )

        val running = MutableStateFlow(false) // accessibility service is switched on
        val active = MutableStateFlow(false)  // scroll mode is on right now

        private fun prefs(c: Context) = c.getSharedPreferences("reel_scroll", Context.MODE_PRIVATE)
        fun enabled(c: Context) = prefs(c).getBoolean("on", true)
        fun setEnabled(c: Context, on: Boolean) = prefs(c).edit().putBoolean("on", on).apply()
        /** true = scroll mode starts by itself when a reel app opens (no hold needed). */
        fun auto(c: Context) = prefs(c).getBoolean("auto", false)
        fun setAuto(c: Context, on: Boolean) = prefs(c).edit().putBoolean("auto", on).apply()
    }
}
