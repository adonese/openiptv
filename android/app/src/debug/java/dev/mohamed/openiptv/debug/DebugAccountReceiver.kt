package dev.mohamed.openiptv.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.mohamed.openiptv.account.AccountSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** ADB-only entry point for exercising the real television account flow on phone AVDs. */
class DebugAccountReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_START_TV_SIGN_IN) return
        if (!context.resources.getBoolean(dev.mohamed.openiptv.R.bool.openiptv_account_enabled)) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                AccountSession.get(context).startTvSignIn()
            }.onSuccess {
                pending.resultCode = 0
                pending.resultData = "Started television sign-in"
            }.onFailure { error ->
                pending.resultCode = 1
                pending.resultData = error.message ?: error.javaClass.simpleName
                Log.e(TAG, "Debug television sign-in failed", error)
            }
            pending.finish()
        }
    }

    companion object {
        const val ACTION_START_TV_SIGN_IN =
            "dev.mohamed.openiptv.community.debug.START_TV_SIGN_IN"
        private const val TAG = "OpenIPTV/DebugAccount"
    }
}
