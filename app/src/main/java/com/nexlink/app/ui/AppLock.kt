package com.nexlink.app.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.nexlink.app.R
import com.nexlink.app.db.PrivacyPrefs
import java.lang.ref.WeakReference

/**
 * App lock: asks for fingerprint / face / the phone's PIN before any NexLink screen is shown,
 * and again after the app has been in the background longer than the chosen timeout.
 *
 * Works for every activity through one ActivityLifecycleCallbacks, so a new screen is covered
 * without having to remember to opt it in. A locked screen gets a solid cover view on top of its
 * content before the first frame is drawn, so nothing flashes before the prompt.
 *
 * Also owns the window-level privacy flags, since they are applied at the same moments:
 *  - while the lock is on, the app-switcher preview is blank (API 33+: no recents screenshot;
 *    older: FLAG_SECURE, which also blocks screenshots — there is no softer option there);
 *  - "Block screenshots" sets FLAG_SECURE everywhere;
 *  - "Incognito keyboard" tells the keyboard not to learn from anything typed in NexLink.
 */
object AppLock : Application.ActivityLifecycleCallbacks {

    private const val COVER_TAG = "nexlink_app_lock_cover"

    /** Screens that must never be blocked. An incoming call has to be answerable. */
    private val EXEMPT = setOf(
        "com.nexlink.app.ui.calls.InCallActivity",
        "com.nexlink.app.SocialOpenActivity"   // invisible trampoline, finishes immediately
    )

    private var started = 0
    private var locked = true          // a fresh process always starts locked
    private var backgroundAt = 0L
    private var promptingIn: WeakReference<Activity>? = null

    private val prompting get() = promptingIn?.get() != null

    fun install(app: Application) = app.registerActivityLifecycleCallbacks(this)

    /** Which authenticators to ask for. STRONG|CREDENTIAL is unsupported before API 30. */
    private fun authenticators() =
        if (Build.VERSION.SDK_INT >= 30) BIOMETRIC_STRONG or DEVICE_CREDENTIAL
        else BIOMETRIC_WEAK or DEVICE_CREDENTIAL

    /** True if this phone has a fingerprint, face or screen lock that the prompt can use. */
    fun canLock(ctx: Context): Boolean =
        BiometricManager.from(ctx).canAuthenticate(authenticators()) == BiometricManager.BIOMETRIC_SUCCESS

    /** Called when the user switches the lock on from inside the (already open) app. */
    fun onEnabled() { locked = false; backgroundAt = 0L }

    /** Re-applies window flags to an open screen after a setting changed. */
    fun refresh(a: Activity) = applyWindowFlags(a)

    private fun enabled(ctx: Context) = PrivacyPrefs.isAppLockEnabled(ctx)

    private fun needsLock(a: Activity) =
        enabled(a) && locked && a.javaClass.name !in EXEMPT

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    override fun onActivityCreated(a: Activity, b: Bundle?) = applyWindowFlags(a)

    override fun onActivityStarted(a: Activity) {
        // Coming back from the background: lock if we were away longer than the timeout.
        // While the prompt itself is up (the PIN screen is a separate activity) we stop and
        // start again, which must not count as leaving.
        if (started == 0 && !locked && !prompting && enabled(a) && backgroundAt != 0L) {
            val away = SystemClock.elapsedRealtime() - backgroundAt
            if (away >= PrivacyPrefs.lockTimeoutSeconds(a) * 1000L) locked = true
        }
        started++
        applyWindowFlags(a)
        if (needsLock(a)) cover(a)
    }

    override fun onActivityResumed(a: Activity) {
        if (needsLock(a)) {
            cover(a)
            if (a is FragmentActivity) prompt(a)
        } else {
            uncover(a)
        }
        if (PrivacyPrefs.isIncognitoKeyboard(a)) {
            a.window?.decorView?.let { applyIncognitoKeyboard(it) }
        }
    }

    override fun onActivityPaused(a: Activity) {}

    override fun onActivityStopped(a: Activity) {
        started = (started - 1).coerceAtLeast(0)
        if (started == 0 && !prompting) backgroundAt = SystemClock.elapsedRealtime()
    }

    override fun onActivitySaveInstanceState(a: Activity, out: Bundle) {}

    override fun onActivityDestroyed(a: Activity) {
        // The prompt dies with its activity (e.g. rotation). Allow the next screen to ask again.
        if (promptingIn?.get() === a) promptingIn = null
    }

    // ── Window flags ──────────────────────────────────────────────────────────

    private fun applyWindowFlags(a: Activity) {
        val lockOn = enabled(a)
        val secure = PrivacyPrefs.isBlockScreenshots(a) || (lockOn && Build.VERSION.SDK_INT < 33)
        if (secure) a.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else a.window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 33) a.setRecentsScreenshotEnabled(!lockOn)
    }

    /** Asks the keyboard not to learn from text typed into any field on this screen. */
    fun applyIncognitoKeyboard(v: View) {
        if (v is EditText && v.inputType != InputType.TYPE_NULL) {
            v.imeOptions = v.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        } else if (v is ViewGroup) {
            for (i in 0 until v.childCount) applyIncognitoKeyboard(v.getChildAt(i))
        }
    }

    // ── Prompt ────────────────────────────────────────────────────────────────

    private fun prompt(a: FragmentActivity) {
        if (prompting) return
        if (!canLock(a)) {
            // The phone's screen lock was removed after app lock was turned on. Without it there
            // is nothing to authenticate against, so don't trap the user out of their messages.
            locked = false
            uncover(a)
            Toast.makeText(a, "App lock is paused: this phone has no screen lock set.", Toast.LENGTH_LONG).show()
            return
        }
        promptingIn = WeakReference(a)
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock NexLink")
            .setSubtitle("Use your fingerprint, face or phone PIN")
            .setAllowedAuthenticators(authenticators())
            .build()
        BiometricPrompt(a, ContextCompat.getMainExecutor(a), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                promptingIn = null
                locked = false
                backgroundAt = 0L
                uncover(a)
            }
            override fun onAuthenticationError(code: Int, msg: CharSequence) {
                // Cancelled or too many attempts: stay covered; the Unlock button tries again.
                promptingIn = null
            }
        }).authenticate(info)
    }

    // ── Cover ─────────────────────────────────────────────────────────────────

    private fun cover(a: Activity) {
        val decor = a.window?.decorView as? ViewGroup ?: return
        if (decor.findViewWithTag<View>(COVER_TAG) != null) return
        decor.addView(buildCover(a), FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun uncover(a: Activity) {
        val decor = a.window?.decorView as? ViewGroup ?: return
        decor.findViewWithTag<View>(COVER_TAG)?.let { decor.removeView(it) }
    }

    private fun buildCover(a: Activity): View {
        fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), a.resources.displayMetrics).toInt()
        val root = FrameLayout(a).apply {
            tag = COVER_TAG
            setBackgroundColor(ContextCompat.getColor(a, R.color.bg))
            isClickable = true          // swallow touches meant for the content underneath
            isFocusable = true
            elevation = dp(100).toFloat()
        }
        val col = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        col.addView(ImageView(a).apply {
            setImageResource(R.drawable.ic_lock)
            setColorFilter(ContextCompat.getColor(a, R.color.accent))
        }, LinearLayout.LayoutParams(dp(56), dp(56)))
        col.addView(TextView(a).apply {
            text = "NexLink is locked"
            setTextColor(ContextCompat.getColor(a, R.color.text))
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })
        col.addView(Button(a).apply {
            text = "Unlock"
            isAllCaps = false
            backgroundTintList = android.content.res.ColorStateList.valueOf(ContextCompat.getColor(a, R.color.accent))
            setTextColor(0xFFFFFFFF.toInt())
            setOnClickListener { (a as? FragmentActivity)?.let { prompt(it) } }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(24) })
        root.addView(col, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        return root
    }
}
