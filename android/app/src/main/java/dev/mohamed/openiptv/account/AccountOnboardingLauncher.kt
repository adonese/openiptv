package dev.mohamed.openiptv.account

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent

/**
 * Entry points for the optional account journey.
 *
 * Automatic launch is deliberately fail-open: account storage or initialization must never keep
 * an existing local-only installation from reaching the player. A forced launch is intended for
 * the Settings screen and always returns to its caller when the onboarding activity is closed.
 */
object AccountOnboardingLauncher {
    /**
     * A one-shot escape hatch for startup instrumentation and Fire TV canary launches.
     *
     * [maybeLaunch] consumes this extra from the supplied intent, so reusing the same Activity
     * intent does not permanently disable the account gate.
     */
    const val EXTRA_SKIP_ONBOARDING_ONCE =
        "dev.mohamed.openiptv.account.extra.SKIP_ONBOARDING_ONCE"

    private const val EXTRA_RETURN_TO_CALLER =
        "dev.mohamed.openiptv.account.extra.RETURN_TO_CALLER"

    /**
     * Starts onboarding when the account session says it is due.
     *
     * Call this near the start of the launcher Activity and return immediately when it returns
     * `true`. The caller is only finished after the onboarding Activity starts successfully.
    */
    @JvmStatic
    @JvmOverloads
    fun maybeLaunch(activity: Activity, sourceIntent: Intent? = activity.intent): Boolean {
        val session = runCatching { AccountSession.get(activity.applicationContext) }
            .getOrNull()
            ?: return false

        // Account synchronization is useful even when a canary intentionally skips the UI.
        runCatching { session.initialize() }

        if (consumeOneShotSkip(sourceIntent)) return false
        val shouldPrompt = runCatching { session.shouldPrompt() }.getOrDefault(false)
        if (!shouldPrompt) return false

        val started = runCatching {
            activity.startActivity(Intent(activity, AccountOnboardingActivity::class.java))
        }.isSuccess
        if (started) activity.finish()
        return started
    }

    /**
     * Opens the account screen explicitly, normally from Settings.
     *
     * Passing `force = false` applies the same session gate as automatic startup. This overload
     * accepts an application Context as well as an Activity so instrumentation can use it safely.
     */
    @JvmStatic
    @JvmOverloads
    fun launch(context: Context, force: Boolean = true): Boolean {
        val session = runCatching { AccountSession.get(context.applicationContext) }
            .getOrNull()
            ?: return false
        runCatching { session.initialize() }
        if (!force && !runCatching { session.shouldPrompt() }.getOrDefault(false)) return false

        val hostActivity = context.findActivity()
        val intent = Intent(context, AccountOnboardingActivity::class.java).apply {
            putExtra(EXTRA_RETURN_TO_CALLER, hostActivity != null)
            if (hostActivity == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    /** Marks an app-launch intent to bypass only its next automatic account gate evaluation. */
    @JvmStatic
    fun skipOnboardingOnce(intent: Intent): Intent = intent.apply {
        putExtra(EXTRA_SKIP_ONBOARDING_ONCE, true)
    }

    internal fun returnsToCaller(intent: Intent?): Boolean =
        intent?.getBooleanExtra(EXTRA_RETURN_TO_CALLER, false) == true

    /** Returns to Settings, or relaunches the app with a consumed one-shot gate bypass. */
    internal fun resumeApplication(
        activity: Activity,
        returnToCaller: Boolean = returnsToCaller(activity.intent),
    ): Boolean {
        if (returnToCaller) {
            activity.finish()
            return true
        }

        val launchIntent = activity.packageManager.getLaunchIntentForPackage(activity.packageName)
            ?: return false
        skipOnboardingOnce(launchIntent)
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val started = runCatching { activity.startActivity(launchIntent) }.isSuccess
        if (started) activity.finish()
        return started
    }

    private fun consumeOneShotSkip(intent: Intent?): Boolean {
        if (intent?.getBooleanExtra(EXTRA_SKIP_ONBOARDING_ONCE, false) != true) return false
        intent.removeExtra(EXTRA_SKIP_ONBOARDING_ONCE)
        return true
    }

    private fun Context.findActivity(): Activity? {
        var candidate: Context? = this
        val visited = HashSet<Context>()
        while (candidate != null && visited.add(candidate)) {
            if (candidate is Activity) return candidate
            candidate = (candidate as? ContextWrapper)?.baseContext
        }
        return null
    }
}
