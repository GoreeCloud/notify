package com.goreecloud.notify.independent

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.goreecloud.ui.material3.GoreeAccent
import com.goreecloud.ui.material3.GoreeCloudExpressiveTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent { GoreeCloudExpressiveTheme(accent = GoreeAccent.Lagoon, reduceMotion = true) { NotifyScreen() } }
    }
}

@Composable
private fun NotifyScreen() {
    var origin by remember { mutableStateOf("") }
    var topic by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var active by remember { mutableStateOf(false) }
    var passwordMode by remember { mutableStateOf(true) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var loggingIn by remember { mutableStateOf(false) }
    var loginJob by remember { mutableStateOf<Job?>(null) }
    var sessionToken by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var priority by remember { mutableIntStateOf(3) }
    var events by remember { mutableStateOf<List<Event>>(emptyList()) }
    var status by remember { mutableStateOf("Connect to your independent Notify server") }
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var publishJob by remember { mutableStateOf<Job?>(null) }
    var session by remember { mutableIntStateOf(0) }
    fun disconnect(reason: String) {
        // Capture only the temporary server session for best-effort revocation.
        val oldOrigin = origin
        val oldToken = if (sessionToken) token else ""
        sessionToken = false
        loginJob?.cancel()
        loginJob = null
        loggingIn = false
        password = ""
        if (oldToken.isNotEmpty()) scope.launch {
            try { Protocol.revoke(oldOrigin, oldToken) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* session still expires on server */ }
        }
        session++
        active = false
        publishJob?.cancel()
        publishJob = null
        sending = false
        token = ""
        title = ""
        message = ""
        events = emptyList()
        status = reason
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) disconnect("Session cleared on leaving the foreground")
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); publishJob?.cancel(); loginJob?.cancel() }
    }
    LaunchedEffect(active, session) {
        if (active) {
            var cursor: Long? = null
            try {
                while (true) {
                    val batch = Protocol.read(origin, topic, token, cursor)
                    coroutineContext.ensureActive()
                    cursor = batch.cursor
                    events = (batch.events.asReversed() + events).take(100)
                    status = "Connected · $topic"
                }
            } catch (e: CancellationException) { throw e }
            catch (e: ProtocolFailure) {
                disconnect(if (e.status == 410) "History gap: reconnect to load retained messages" else "Connection stopped · HTTP ${e.status}")
            } catch (_: Exception) { disconnect("Connection stopped · check HTTPS and server") }
        }
    }
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        LazyColumn(modifier = Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Text("GoreeCloud Notify", style = MaterialTheme.typography.headlineMedium)
                Text("Independent server · Development preview", style = MaterialTheme.typography.bodyMedium)
                Text(status, color = MaterialTheme.colorScheme.primary)
            }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Connection", style = MaterialTheme.typography.titleLarge)
                        OutlinedTextField(origin, { origin = it }, label = { Text("HTTPS server origin") }, enabled = !active && !sending && !loggingIn, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(topic, { topic = it }, label = { Text("Topic") }, enabled = !active && !sending && !loggingIn, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(selected = passwordMode, onClick = { passwordMode = true; token = ""; password = "" }, label = { Text("Account") }, enabled = !active && !loggingIn && !sending)
                            FilterChip(selected = !passwordMode, onClick = { passwordMode = false; token = ""; password = "" }, label = { Text("Access token") }, enabled = !active && !loggingIn && !sending)
                        }
                        if (passwordMode) {
                            OutlinedTextField(username, { username = it.take(64) }, label = { Text("Username") }, enabled = !active && !loggingIn && !sending, singleLine = true, modifier = Modifier.fillMaxWidth())
                            OutlinedTextField(password, { password = it.take(256) }, label = { Text("Password") }, visualTransformation = PasswordVisualTransformation(), enabled = !active && !loggingIn && !sending, singleLine = true, modifier = Modifier.fillMaxWidth())
                        } else {
                            OutlinedTextField(token, { token = it.take(64) }, label = { Text("Access token") }, visualTransformation = PasswordVisualTransformation(), enabled = !active && !loggingIn && !sending, singleLine = true, modifier = Modifier.fillMaxWidth())
                        }
                        Button(onClick = {
                            if (active || loggingIn) { disconnect("Disconnected") }
                            else if (passwordMode) {
                                try {
                                    Protocol.endpoint(origin, topic)
                                    require(Protocol.validLogin(username,password))
                                    session++
                                    val generation = session
                                    val loginOrigin = origin
                                    val loginUser = username
                                    val loginPassword = password
                                    password = ""
                                    loggingIn = true
                                    status = "Signing in…"
                                    loginJob = scope.launch {
                                        try {
                                            val issued = Protocol.login(loginOrigin, loginUser, loginPassword)
                                            coroutineContext.ensureActive()
                                            if (generation == session) {
                                                token = issued; sessionToken = true; events = emptyList(); active = true
                                                status = "Connecting…"
                                            }
                                        } catch (e: CancellationException) { throw e }
                                        catch (e: ProtocolFailure) {
                                            if (generation == session) status = if (e.status == 429) "Login throttled · try again later" else "Login failed · HTTP ${e.status}"
                                        } catch (_: Exception) {
                                            if (generation == session) status = "Login failed · check HTTPS and server"
                                        } finally {
                                            if (generation == session) loggingIn = false
                                        }
                                    }
                                } catch (_: Exception) { status = "Enter a valid HTTPS origin, topic, username and password" }
                            } else {
                                try { Protocol.endpoint(origin, topic); require(Protocol.validToken(token)); events = emptyList(); session++; active = true; status = "Connecting…" }
                                catch (_: Exception) { status = "Enter a valid HTTPS origin, topic and 64-character token" }
                            }
                        }, enabled = active || loggingIn || !sending, modifier = Modifier.fillMaxWidth()) { Text(if (active || loggingIn) "Disconnect" else if (passwordMode) "Sign in" else "Connect") }
                        Text("Credentials, drafts and inbox are cleared on leaving the foreground. No background delivery.", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (active) item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Publish", style = MaterialTheme.typography.titleLarge)
                        OutlinedTextField(title, { title = it.take(256) }, label = { Text("Title") }, enabled = !sending, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(message, { message = it.take(4096) }, label = { Text("Message") }, enabled = !sending, modifier = Modifier.fillMaxWidth())
                        Text("Priority $priority")
                        Slider(value = priority.toFloat(), onValueChange = { priority = it.toInt() }, valueRange = 1f..5f, steps = 3, enabled = !sending)
                        Button(enabled = !sending && message.isNotBlank(), onClick = {
                            sending = true
                            val generation = session
                            publishJob = scope.launch {
                                try {
                                    Protocol.publish(origin, topic, token, title, message, priority)
                                    coroutineContext.ensureActive()
                                    if (generation == session) { title = ""; message = ""; status = "Published" }
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { if (generation == session) status = "Publish failed or outcome uncertain; do not retry automatically" }
                                finally { if (generation == session) sending = false }
                            }
                        }) { Text(if (sending) "Sending…" else "Send notification") }
                    }
                }
            }
            item { Text("Inbox · ${events.size}", style = MaterialTheme.typography.titleLarge) }
            if (events.isEmpty()) item { Text("No notifications in this session.") }
            items(events, key = { it.id }) { event ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(event.title.ifBlank { "Notification" }, style = MaterialTheme.typography.titleMedium)
                        Text(event.message)
                        Text("Priority ${event.priority} · #${event.id}", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}
