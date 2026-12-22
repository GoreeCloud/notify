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
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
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
import com.goreecloud.notify.SignIn
import com.goreecloud.notify.net.NotifyApi
import com.goreecloud.notify.net.ServerAddress
import com.goreecloud.notify.receive.ReceiverService
import com.goreecloud.ui.material3.GoreeExpressiveButton
import kotlinx.coroutines.launch

@Composable
fun SetupScreen(app: NotifyApp, notice: Int?, onConnected: () -> Unit) {
    val scope = rememberCoroutineScope()
    var address by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf(Build.MODEL.take(60)) }
    // Not saved: the token must not reach Android's saved screen state.
    val typed = remember { TextFieldState() }
    var badAddress by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf(notice) }
    var busy by remember { mutableStateOf(false) }

    fun connect() {
        val server = ServerAddress.parse(address, SignIn.LOCAL_TEST_SERVER)
        badAddress = server == null
        if (server == null) return
        val token = typed.text.toString().trim()
        busy = true
        problem = null
        scope.launch {
            // Checks the address and sign-in before anything is kept on the phone.
            when (val answer = ask { NotifyApi(server) { token }.devices() }) {
                is Loaded.Failed -> problem = answer.message
                else -> {
                    app.session.begin(server, name.trim(), token)
                    ReceiverService.start(app)
                    onConnected()
                }
            }
            busy = false
        }
    }

    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 480.dp).fillMaxWidth().padding(top = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Bell()
            Text(stringResource(R.string.tagline), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ScreenTitle(stringResource(R.string.setup_title), Modifier.padding(top = 16.dp))
            if (SignIn.AVAILABLE) {
                OutlinedTextField(
                    address, { address = it; badAddress = false }, Modifier.fillMaxWidth().testTag("address"), enabled = !busy, singleLine = true,
                    label = { Text(stringResource(R.string.server_address)) }, isError = badAddress,
                    supportingText = { Text(stringResource(if (badAddress) R.string.server_address_error else R.string.server_address_help)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                )
                OutlinedTextField(
                    name, { name = it.take(60) }, Modifier.fillMaxWidth().testTag("name"), enabled = !busy, singleLine = true,
                    label = { Text(stringResource(R.string.device_name)) },
                )
            }
            SignIn.Form(typed, Modifier.fillMaxWidth())
            problem?.let {
                Text(
                    stringResource(it), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (SignIn.AVAILABLE) GoreeExpressiveButton(
                stringResource(R.string.connect), ::connect, Modifier.fillMaxWidth().testTag("connect"),
                enabled = address.isNotBlank() && name.isNotBlank() && typed.text.isNotBlank(),
                busyLabel = if (busy) stringResource(R.string.connecting) else null,
            )
        }
    }
}

/** The official Notify icon, drawn from the same shapes as the launcher icon. */
@Composable
private fun Bell() = Box(
    Modifier.size(72.dp).clip(RoundedCornerShape(18.dp)).background(Brush.linearGradient(listOf(Color(0xFF7277ED), Color(0xFF4B62C8)))),
    contentAlignment = Alignment.Center,
) { Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.requiredSize(88.dp)) }
