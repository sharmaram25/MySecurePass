package com.mysecurepass.security

import android.app.Activity
import android.os.Build
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.annotation.RequiresApi
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.mysecurepass.container
import com.mysecurepass.data.SecurityEvent
import java.util.function.Consumer

/**
 * Window-level defences applied to every activity that can show or accept secrets.
 *
 * - **FLAG_SECURE**: no screenshots, no screen recording, blank in recent apps (on by default).
 * - **Overlay hiding** (Android 12+): other apps' floating windows are hidden while ours is shown,
 *   which defeats tapjacking (a transparent overlay tricking you into tapping "Export" or "Delete").
 * - **Screen-recording detection** (Android 15+): if screenshots are allowed and a recording starts,
 *   every secret on screen is masked until it stops.
 * - **Screenshot detection** (Android 14+): if screenshots are allowed, taking one is recorded in the
 *   access log.
 */
object ScreenGuard {

    fun install(activity: ComponentActivity, secure: Boolean = true) {
        if (secure) setSecure(activity, true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) activity.window.setHideOverlayWindows(true)
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            private val recording = if (Build.VERSION.SDK_INT >= 35) RecordingWatcher(activity) else null
            private val capture = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) CaptureWatcher(activity) else null

            override fun onStart(owner: LifecycleOwner) {
                if (Build.VERSION.SDK_INT >= 35) recording?.start()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) capture?.start()
            }

            override fun onStop(owner: LifecycleOwner) {
                if (Build.VERSION.SDK_INT >= 35) recording?.stop()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) capture?.stop()
            }
        })
    }

    fun setSecure(activity: Activity, secure: Boolean) {
        if (secure) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) activity.setRecentsScreenshotEnabled(!secure)
    }

    @RequiresApi(35)
    private class RecordingWatcher(private val activity: Activity) {
        private val callback = Consumer<Int> { state -> update(state) }

        private fun update(state: Int) {
            activity.container.screenRecording.value = state == WindowManager.SCREEN_RECORDING_STATE_VISIBLE
        }

        fun start() = runCatching { update(activity.windowManager.addScreenRecordingCallback(activity.mainExecutor, callback)) }
        fun stop() = runCatching {
            activity.windowManager.removeScreenRecordingCallback(callback)
            activity.container.screenRecording.value = false
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private class CaptureWatcher(private val activity: Activity) {
        private val callback = Activity.ScreenCaptureCallback {
            activity.container.securityLog.recordThrottled(SecurityEvent.SCREENSHOT_TAKEN, withinMs = 5_000)
        }

        fun start() = runCatching { activity.registerScreenCaptureCallback(activity.mainExecutor, callback) }
        fun stop() = runCatching { activity.unregisterScreenCaptureCallback(callback) }
    }
}
