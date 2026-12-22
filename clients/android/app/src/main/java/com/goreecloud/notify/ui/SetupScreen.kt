package com.goreecloud.notify.ui

import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.goreecloud.notify.NotifyApp
import com.goreecloud.notify.R
import com.goreecloud.notify.net.ServerAddress
import com.goreecloud.notify.signin.SignInStep
import com.goreecloud.ui.material3.GoreeButtonVariant
import com.goreecloud.ui.material3.GoreeExpressiveButton

@Composable
fun SetupScreen(app: NotifyApp, notice: Int?) {
    val context = LocalContext.current
    val step by app.signIn.step.collectAsState()
    var address by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf(Build.MODEL.take(60)) }
    var badAddress by remember { mutableStateOf(false) }
    val waiting = step == SignInStep.Working || step == SignInStep.InBrowser

    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 480.dp).fillMaxWidth().padding(top = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Bell()
            Text(stringResource(R.string.tagline), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ScreenTitle(stringResource(R.string.setup_title), Modifier.padding(top = 16.dp))
            OutlinedTextField(
                address, { address = it; badAddress = false }, Modifier.fillMaxWidth().testTag("address"), enabled = !waiting, singleLine = true,
                label = { Text(stringResource(R.string.server_address)) }, isError = badAddress,
                supportingText = { Text(stringResource(if (badAddress) R.string.server_address_error else R.string.server_address_help)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
            )
            OutlinedTextField(
                name, { name = it.take(60) }, Modifier.fillMaxWidth().testTag("name"), enabled = !waiting, singleLine = true,
                label = { Text(stringResource(R.string.device_name)) },
            )
            val problem = (step as? SignInStep.Failed)?.message ?: notice.takeIf { step == SignInStep.Idle }
            problem?.let {
                Text(
                    stringResource(it), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
                )
            }
            GoreeExpressiveButton(
                stringResource(R.string.sign_in), {
                    val server = ServerAddress.parse(address)
                    badAddress = server == null
                    if (server != null) app.signIn.start(context, server, name.trim())
                }, Modifier.fillMaxWidth().testTag("sign-in"), enabled = address.isNotBlank() && name.isNotBlank(),
                busyLabel = when (step) {
                    SignInStep.Working -> stringResource(R.string.connecting)
                    SignInStep.InBrowser -> stringResource(R.string.continue_in_browser)
                    else -> null
                },
            )
            if (waiting) GoreeExpressiveButton(stringResource(R.string.cancel), app.signIn::cancel, Modifier.fillMaxWidth(), GoreeButtonVariant.Quiet)
            Text(stringResource(R.string.sign_in_help), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The official Notify icon, drawn from the same shapes as the launcher icon. */
@Composable
private fun Bell() = Box(
    Modifier.size(72.dp).clip(RoundedCornerShape(18.dp)).background(Brush.linearGradient(listOf(Color(0xFF7277ED), Color(0xFF4B62C8)))),
    contentAlignment = Alignment.Center,
) { Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.requiredSize(88.dp)) }
