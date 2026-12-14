package dev.vratik.anc

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Path
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Case dial -> reel scroller. The dial (set to "volume" on the buds) moves the phone's media
 * volume one step. While a short-video app is on screen we put the volume back and swipe to the
 * next / previous video instead. The phone's own volume buttons are left alone.
 */
class ReelScrollService : AccessibilityService() {
    private lateinit var audio: AudioManager
    private var restored = -1      // volume we just put back; the broadcast for it is ours, not the dial
    private var restoredAt = 0L
    private var lastSwipe = 0L
    private var lastPhoneKey = 0L

    private val volume = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.getIntExtra(EXTRA_STREAM, -1) != AudioManager.STREAM_MUSIC) return
            val now = i.getIntExtra(EXTRA_VALUE, -1)
            val prev = i.getIntExtra(EXTRA_PREV, -1)
            if (now < 0 || prev < 0 || now == prev) return
            val t = SystemClock.uptimeMillis()
            if (now == restored && t - restoredAt < 1000) { restored = -1; return }
            if (t - lastPhoneKey < 400) return                       // phone's volume buttons
            if (kotlin.math.abs(now - prev) > 3) return              // a jump, not a dial click
            if (!enabled(c)) return
            val app = rootInActiveWindow?.packageName?.toString() ?: return
            if (app !in APPS) return
            // Only ever goes back to the level that was already set, never louder.
            restored = prev; restoredAt = t
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, prev, 0)
            swipe(next = now > prev, app = app)
        }
    }

    private fun swipe(next: Boolean, app: String) {
        val t = SystemClock.uptimeMillis()
        if (t - lastSwipe < GAP_MS) return
        lastSwipe = t
        val m = resources.displayMetrics
        val x = m.widthPixels / 2f
        val from = m.heightPixels * (if (next) 0.70f else 0.30f)
        val to = m.heightPixels * (if (next) 0.30f else 0.70f)
        val path = Path().apply { moveTo(x, from); lineTo(x, to) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 120))
            .build()
        val ok = dispatchGesture(gesture, null, null)
        AppLog.d("reel scroll ${if (next) "next" else "previous"} in $app${if (ok) "" else " (gesture refused)"}")
    }

    override fun onServiceConnected() {
        audio = getSystemService(AudioManager::class.java)
        val filter = IntentFilter(ACTION)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(volume, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(volume, filter)
        running.value = true
        AppLog.d("reel scroll service on")
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            lastPhoneKey = SystemClock.uptimeMillis()
        }
        return false // never swallow the key
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        runCatching { unregisterReceiver(volume) }
        running.value = false
        super.onDestroy()
    }

    companion object {
        // Hidden but stable AudioManager broadcast for "a stream's volume changed".
        private const val ACTION = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_STREAM = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val EXTRA_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
        private const val EXTRA_PREV = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"
        private const val GAP_MS = 250L

        /** Apps where the dial scrolls instead of changing volume. */
        val APPS = setOf(
            "com.instagram.android",
            "com.zhiliaoapp.musically", // TikTok
            "com.ss.android.ugc.trill", // TikTok (some regions)
        )

        val running = MutableStateFlow(false)
        private fun prefs(c: Context) = c.getSharedPreferences("reel_scroll", Context.MODE_PRIVATE)
        fun enabled(c: Context) = prefs(c).getBoolean("on", true)
        fun setEnabled(c: Context, on: Boolean) = prefs(c).edit().putBoolean("on", on).apply()
    }
}
