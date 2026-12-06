package com.example.myapplication

import android.animation.ObjectAnimator
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import androidx.appcompat.app.AppCompatActivity

/**
 * Launcher splash: white (light) / black (dark) screen with the stacked
 * "mark + فايندز + finds" lockup centred — matching the splash mockup exactly.
 *
 * The flower mark spins 180° into place while the wordmark stays upright. The
 * mark is 8-fold symmetric, so starting at -180° is visually identical to the
 * static lockup drawn by the window background, which makes the hand-off from
 * the system splash seamless.
 */
class SplashActivity : AppCompatActivity() {
    // AppCompatActivity so the in-app Light/Dark setting (AppCompatDelegate) is honoured too.

    private val handler = Handler(Looper.getMainLooper())
    private val openMain = Runnable { goToMain() }
    private var markSpin: ObjectAnimator? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Launcher tapped while the app task is already alive (some launchers re-deliver
        // MAIN/LAUNCHER on top of the existing task): just resume what was there.
        if (!isTaskRoot && intent?.action == Intent.ACTION_MAIN &&
            intent?.hasCategory(Intent.CATEGORY_LAUNCHER) == true
        ) {
            finish()
            return
        }

        setContentView(R.layout.activity_splash)
        startLogoAnimation()
        handler.postDelayed(openMain, SPLASH_DURATION_MS)
    }

    private fun startLogoAnimation() {
        val mark = findViewById<ImageView>(R.id.ivSplashMark)

        // -180° and 0° render identically for this symmetric mark, so the first
        // animated frame matches the static window-background lockup.
        mark.rotation = -180f
        markSpin = ObjectAnimator.ofFloat(mark, View.ROTATION, -180f, 0f).apply {
            duration = MARK_SPIN_DURATION_MS
            startDelay = MARK_SPIN_START_DELAY_MS
            interpolator = DecelerateInterpolator()
            start()
        }
    }

    private fun goToMain() {
        if (isFinishing) return
        val main = Intent(this, MainActivity::class.java).apply {
            // Forward anything we were launched with (extras / data) to the home screen.
            intent?.extras?.let { putExtras(it) }
            intent?.data?.let { data = it }
        }
        startActivity(main)
        finish()
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, android.R.anim.fade_in, android.R.anim.fade_out)
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, android.R.anim.fade_in, android.R.anim.fade_out)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(openMain)
        markSpin?.cancel()
        super.onDestroy()
    }

    companion object {
        private const val SPLASH_DURATION_MS = 1700L
        private const val MARK_SPIN_DURATION_MS = 1000L
        private const val MARK_SPIN_START_DELAY_MS = 120L
    }
}

