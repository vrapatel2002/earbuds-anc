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
    private var phoneKeyDownAt = 0L   // 0 = no phone volume button is held
    private var phoneKeyUpAt = 0L

    /**
     * True while a phone volume button is held and for a moment after it is let go.
     * A held button keeps changing the volume without sending us more key events, and the
     * "volume changed" notice can arrive late, so one short window after the press is not enough.
     */
    private fun phoneButton(): Boolean {
        val t = SystemClock.uptimeMillis()
        val held = phoneKeyDownAt != 0L && t - phoneKeyDownAt < 15_000 // 15 s cap in case an "up" is lost
        return held || t - phoneKeyUpAt < PHONE_KEY_TAIL_MS
    }
    private var session: MediaSession? = null

    private var seen = -1          // last media volume we were told about
    private var restoring = false

    // The buds change their own volume the instant the dial turns, before the phone hears about
    // it, so one step is always audible for a moment. We set it back once, shortly after the last
    // click. The live log shows the set-back does reach the buds (the next click starts from the
    // held level again). If a log ever shows a two-step jump ("5 -> 7"), this delay is too short.
    private val restore = Runnable {
        if (!scroll || base < 0) return@Runnable
        val now = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        AppLog.d("reel vol restore $now -> $base")
        if (now != base) {
            restoring = true
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, base, 0) // back to the held level, never above it
        }
    }

    private val volume = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (!scroll || i.getIntExtra(EXTRA_STREAM, -1) != AudioManager.STREAM_MUSIC) return
            val now = i.getIntExtra(EXTRA_VALUE, -1)
            if (now < 0 || base < 0 || now == seen) return
            val before = seen
            seen = now
            if (restoring && now == base) { restoring = false; return } // our own restore
            // Phone buttons or a dragged slider are a real volume change: follow it.
            if (phoneButton() || kotlin.math.abs(now - before) > 3) {
                AppLog.d("reel vol real change $before -> $now")
                base = now
                main.removeCallbacks(restore)
                return
            }
            AppLog.d("reel vol dial $before -> $now (held $base)")
            swipe(next = now > before)
            main.removeCallbacks(restore)
            main.postDelayed(restore, RESTORE_MS)
        }
    }

    // Another app that plays a sound can take the dial's presses away from us. While scroll mode
    // is on, claim them again every 20 s, and leave a line in the log so silence means "not running".
    private val keepKeys = object : Runnable {
        override fun run() {
            if (!scroll) return
            playSilence()
            AppLog.d("reel alive in $app (volume ${audio.getStreamVolume(AudioManager.STREAM_MUSIC)}, held $base)")
            main.postDelayed(this, KEEP_MS)
        }
    }

    private fun setScroll(on: Boolean) {
        if (on == scroll) return
        scroll = on
        active.value = on
        // "Turn scrolls" off: while scrolling the dial's turn is switched off inside the buds, so the
        // volume cannot move at all; single / double press do the scrolling. Back to volume on exit.
        if (!turnScrolls(this)) {
            val ok = Buds.setDialTurn(volume = !on)
            if (!ok && on) AppLog.d("reel: buds not connected here, so the turn still scrolls (and nudges volume)")
        }
        if (on) {
            base = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            seen = base
            restoring = false
            grabKeys()
            main.removeCallbacks(keepKeys)
            main.postDelayed(keepKeys, KEEP_MS)
        } else {
            main.removeCallbacks(restore)
            main.removeCallbacks(keepKeys)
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
                    AppLog.d("reel key ${KeyEvent.keyCodeToString(e.keyCode)} ${if (e.action == KeyEvent.ACTION_DOWN) "down" else "up"}")
                    if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) onDialKey(e.keyCode)
                    return true
                }

                // Some Bluetooth paths skip the key and call these directly.
                override fun onSkipToNext() = onControl("next") { swipe(next = true) }
                override fun onFastForward() = onControl("fast-forward") { swipe(next = true) }
                override fun onSkipToPrevious() = onControl("previous") { swipe(next = false) }
                override fun onRewind() = onControl("rewind") { swipe(next = false) }
                override fun onPlay() = onControl("play") { like() }
                override fun onPause() = onControl("pause") { like() }
                override fun onStop() = onControl("stop") { like() }
            })
            setPlaybackState(
                PlaybackState.Builder()
                    .setActions(
                        PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                            PlaybackState.ACTION_STOP or PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND or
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

    private fun onControl(name: String, act: () -> Unit) {
        AppLog.d("reel control $name")
        act()
    }

    private fun onDialKey(code: Int) {
        when (code) {
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> swipe(next = true)
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_REWIND -> swipe(next = false)
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_HEADSETHOOK -> like()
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
        if (inReelApp) AppLog.d(
            "reel app open: $pkg, enabled=${enabled(this)}, " +
                if (auto(this)) "scroll starts now" else "waiting for a hold on the dial (buds connected=${Buds.ui.value.connected})"
        )
        setScroll(inReelApp && enabled(this) && auto(this))
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val t = SystemClock.uptimeMillis()
            if (event.action == KeyEvent.ACTION_DOWN) {
                phoneKeyDownAt = t
            } else {
                phoneKeyDownAt = 0L
                phoneKeyUpAt = t
            }
            // A phone button is never a dial click: drop any restore the dial had queued.
            main.removeCallbacks(restore)
            if (scroll) AppLog.d("reel phone key ${if (event.action == KeyEvent.ACTION_DOWN) "down" else "up"}")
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
        private const val RESTORE_MS = 100L // 350 worked (live log 2026-12-14) but the step was audible for that long
        private const val KEEP_MS = 20_000L
        private const val PHONE_KEY_TAIL_MS = 1200L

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
        /** true = turning the dial scrolls too (volume flickers one step); false = presses only, volume never moves. */
        fun turnScrolls(c: Context) = prefs(c).getBoolean("turn", true)
        fun setTurnScrolls(c: Context, on: Boolean) {
            prefs(c).edit().putBoolean("turn", on).apply()
            if (on) Buds.setDialTurn(volume = true) // never leave the turn switched off by accident
        }
    }
}
