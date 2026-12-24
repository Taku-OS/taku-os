package org.agentos.agent.home.ui.onboarding

import android.accounts.AccountManager
import android.app.Activity
import android.content.pm.ApplicationInfo
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.agentos.agent.home.onboarding.GooglePhase
import org.agentos.agent.home.onboarding.GoogleSignIn
import org.agentos.agent.home.onboarding.OnboardingAction

private const val GOOGLE = "com.google"

/** 18–18.3. Android owns account selection, adding an account and any authentication challenge.
 * Choosing a device account does not grant Gmail or Calendar scopes or manufacture Feed items. */
@Composable
internal fun GoogleStep(actions: OnboardingActions) {
  val context = LocalContext.current
  val manager = remember(context) { AccountManager.get(context) }
  val phase by GoogleSignIn.status.collectAsStateWithLifecycle()
  val host = remember { GoogleChooser() }
  // The launcher stores its own unique request key across recreation. Rebind before registering
  // it, since registration can synchronously deliver a pending result. Never save the account.
  var pending by rememberSaveable { mutableStateOf(false) }
  DisposableEffect(host) {
    GoogleSignIn.attach(host, pending)
    onDispose { GoogleSignIn.detach(host) }
  }
  val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { reply ->
    pending = false
    val result = try {
      val type = reply.data?.getStringExtra(AccountManager.KEY_ACCOUNT_TYPE)
      val name = reply.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
      when {
        reply.resultCode == Activity.RESULT_CANCELED -> GooglePhase.READY
        reply.resultCode == Activity.RESULT_OK && type == GOOGLE && !name.isNullOrBlank() &&
          manager.getAccountsByType(GOOGLE).any { it.name == name } -> GooglePhase.CONNECTED
        else -> GooglePhase.FAILED
      }
    } catch (_: RuntimeException) { GooglePhase.FAILED }
    GoogleSignIn.result(host, result)
  }
  DisposableEffect(host, context) {
    host.start = {
      try {
        val supported = manager.authenticatorTypes.any {
          it.type == GOOGLE && it.packageName == "com.google.android.gms" &&
            context.packageManager.getApplicationInfo(it.packageName, 0).flags and ApplicationInfo.FLAG_SYSTEM != 0
        }
        if (!supported) GoogleSignIn.result(host, GooglePhase.UNAVAILABLE)
        else {
          pending = true
          launcher.launch(AccountManager.newChooseAccountIntent(null, null, arrayOf(GOOGLE), null, null, null, null))
        }
      } catch (_: Exception) {
        pending = false
        GoogleSignIn.result(host, GooglePhase.UNAVAILABLE)
      }
    }
    onDispose { host.start = {} }
  }

  when (phase) {
    GooglePhase.CONNECTED -> {
      Message("Google account connected. Choose which apps can share data in Settings.")
      Row(Modifier.fillMaxWidth()) {
        IslandButton("Continue", IslandButtonStyle.Primary, !actions.busy) { actions.perform(OnboardingAction.GOOGLE_CONNECTED) }
      }
    }
    GooglePhase.CONNECTING -> {
      ConnectionNotice("Connecting to Google…")
      Row(Modifier.fillMaxWidth()) {
        IslandButton("Skip for now", IslandButtonStyle.Secondary, !actions.busy) { actions.perform(OnboardingAction.GOOGLE_SKIP) }
      }
    }
    else -> {
      Message("Let’s bring your emails and plans together.", minLines = 2)
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        IslandButton("Skip for now", IslandButtonStyle.Secondary, !actions.busy) { actions.perform(OnboardingAction.GOOGLE_SKIP) }
        IslandButton("Sign in to Google", IslandButtonStyle.Google, !actions.busy, compact = true) {
          if (GoogleSignIn.status.value == GooglePhase.READY) GoogleSignIn.request()
        }
      }
      if (phase == GooglePhase.UNAVAILABLE || phase == GooglePhase.FAILED) {
        OnboardingDialog(
          if (phase == GooglePhase.UNAVAILABLE) "Google sign-in unavailable" else "Couldn’t connect",
          if (phase == GooglePhase.UNAVAILABLE) "This device can’t open Google sign-in. You can continue without an account."
          else "Try signing in again, or connect your Google account later in Settings.",
          "Skip for now", "Try again",
          onDismiss = { actions.perform(OnboardingAction.GOOGLE_SKIP) },
          onConfirm = {
            if (GoogleSignIn.status.value == phase) GoogleSignIn.request()
          },
        )
      }
    }
  }
}

private class GoogleChooser : () -> Unit {
  lateinit var start: () -> Unit
  override fun invoke() = start()
}
