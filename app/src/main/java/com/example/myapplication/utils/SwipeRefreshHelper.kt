package com.example.myapplication.utils

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.core.content.ContextCompat
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.example.myapplication.R
import java.util.WeakHashMap

object SwipeRefreshHelper {

    const val MIN_REFRESH_DURATION_MS = 600L
    // ERM motors (devices without amplitude control, e.g. Infinix/Redmi/Galaxy A) need ~75ms
    // to overcome rotor spin-up inertia (matching WhatsApp's 75ms haptic pulse);
    // LRA / amplitude-controlled motors spin up faster so 55ms at full amplitude gives the same crisp tap.
    private const val ERM_REFRESH_VIBRATION_MS = 75L
    private const val LRA_REFRESH_VIBRATION_MS = 55L
    private const val LRA_REFRESH_VIBRATION_AMPLITUDE = 255

    private val refreshStartTimes = WeakHashMap<SwipeRefreshLayout, Long>()

    /**
     * Triggers a crisp, reliable medium haptic vibration for any refresh action.
     * Uses Vibrator/VibrationEffect directly (with USAGE_MEDIA/USAGE_GAME so OEMs
     * like Samsung/Xiaomi don't suppress it when "Touch interactions" or ringer is off),
     * falling back to View haptic feedback if no hardware vibrator service is available.
     */
    fun performRefreshHaptic(view: View) {
        if (!vibrateRefreshImpact(view.context)) {
            val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
            } else {
                HapticFeedbackConstants.KEYBOARD_TAP
            }
            @Suppress("DEPRECATION")
            view.performHapticFeedback(
                constant,
                HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING or
                    HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
            )
        }
    }

    /**
     * Context overload for programmatic/navigation-triggered refreshes where a target View isn't passed.
     */
    fun performRefreshHaptic(context: Context) {
        vibrateRefreshImpact(context)
    }

    private fun vibrateRefreshImpact(context: Context): Boolean {
        return try {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator == null || !vibrator.hasVibrator()) return false

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val hasAmp = vibrator.hasAmplitudeControl()
                val durationMs = if (hasAmp) LRA_REFRESH_VIBRATION_MS else ERM_REFRESH_VIBRATION_MS
                val amplitude = if (hasAmp) LRA_REFRESH_VIBRATION_AMPLITUDE else VibrationEffect.DEFAULT_AMPLITUDE
                val effect = VibrationEffect.createOneShot(durationMs, amplitude)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val attrs = VibrationAttributes.createForUsage(VibrationAttributes.USAGE_MEDIA)
                    vibrator.vibrate(effect, attrs)
                } else {
                    val audioAttrs = AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .build()
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(effect, audioAttrs)
                }
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(ERM_REFRESH_VIBRATION_MS)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Configures a SwipeRefreshLayout with the brand colors, smooth physics,
     * one short haptic vibration on refresh trigger, and timestamp tracking for min spinner duration.
     */
    fun setup(
        swipeRefresh: SwipeRefreshLayout,
        onRefresh: () -> Unit
    ) {
        val context = swipeRefresh.context
        swipeRefresh.setColorSchemeColors(
            ContextCompat.getColor(context, R.color.find_primary),
            ContextCompat.getColor(context, R.color.find_active_blue)
        )
        swipeRefresh.setProgressBackgroundColorSchemeColor(
            ContextCompat.getColor(context, R.color.surface_primary)
        )
        // Smooth trigger distance
        val density = context.resources.displayMetrics.density
        swipeRefresh.setDistanceToTriggerSync((80 * density).toInt())
        swipeRefresh.setOnRefreshListener {
            performRefreshHaptic(swipeRefresh)
            refreshStartTimes[swipeRefresh] = SystemClock.uptimeMillis()
            onRefresh()
        }
    }

    /**
     * Manually mark a refresh as started (for programmatic triggers),
     * setting isRefreshing = true, vibrating if [withHaptic] is true, and tracking the start time.
     */
    fun startRefreshing(swipeRefresh: SwipeRefreshLayout, withHaptic: Boolean = true) {
        if (withHaptic) {
            performRefreshHaptic(swipeRefresh)
        }
        swipeRefresh.isRefreshing = true
        refreshStartTimes[swipeRefresh] = SystemClock.uptimeMillis()
    }

    /**
     * Stops refreshing, guaranteeing the spinner remains visible for at least
     * [minDurationMs] (~600 ms) so it never flashes when the network responds instantly.
     */
    fun stopRefreshing(
        swipeRefresh: SwipeRefreshLayout?,
        minDurationMs: Long = MIN_REFRESH_DURATION_MS
    ) {
        if (swipeRefresh == null) return
        val startTime = refreshStartTimes[swipeRefresh] ?: 0L
        val elapsed = SystemClock.uptimeMillis() - startTime
        val remaining = minDurationMs - elapsed
        if (startTime > 0 && remaining > 0) {
            swipeRefresh.postDelayed({
                swipeRefresh.isRefreshing = false
                refreshStartTimes.remove(swipeRefresh)
            }, remaining)
        } else {
            swipeRefresh.isRefreshing = false
            refreshStartTimes.remove(swipeRefresh)
        }
    }
}
