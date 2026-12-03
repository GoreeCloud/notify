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
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
import kotlinx.coroutines.coroutineScope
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
    var grants by remember { mutableStateOf<List<Grant>>(emptyList()) }
    var publishTopic by remember { mutableStateOf("") }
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
    val context = LocalContext.current.applicationContext
    val vault = remember(context) { ConnectionVault(context) }
    var vaultBusy by remember { mutableStateOf(false) }
    var vaultStatus by remember { mutableStateOf("") }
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
        grants = emptyList()
        publishTopic = ""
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
            val generation = session
            val connectedOrigin = origin
            val connectedToken = token
            val requested = Protocol.parseTopics(topic)
            try {
                val discovered = Protocol.grants(connectedOrigin, connectedToken)
                coroutineContext.ensureActive()
                require(generation == session)
                val selected = requested.map { name -> discovered.firstOrNull { it.topic == name }
                    ?: throw IllegalArgumentException("Topic not granted") }
                grants = selected
                publishTopic = selected.filter { it.write }.singleOrNull()?.topic ?: ""
                status = "Connected · ${selected.size} topics"
                coroutineScope {
                    for (grant in selected.filter { it.read }) launch {
                        var cursor: Long? = null
                        while (true) {
                            val batch = Protocol.read(connectedOrigin, grant.topic, connectedToken, cursor)
                            coroutineContext.ensureActive()
                            if (generation != session) return@launch
                            cursor = batch.cursor
                            events = mergeInbox(events, batch.events)
                        }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: ProtocolFailure) {
                if (generation == session) disconnect(if (e.status == 410) "History gap: reconnect to load retained messages" else "Connection stopped · HTTP ${e.status}")
            } catch (_: Exception) { if (generation == session) disconnect("Connection stopped · check HTTPS, server and topic grants") }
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
                        OutlinedTextField(topic, { topic = it }, label = { Text("Topics (1–4, comma separated)") }, enabled = !active && !sending && !loggingIn, singleLine = true, modifier = Modifier.fillMaxWidth())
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
                                    Protocol.parseTopics(topic).forEach { Protocol.endpoint(origin, it) }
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
                                try { Protocol.parseTopics(topic).forEach { Protocol.endpoint(origin, it) }; require(Protocol.validToken(token)); events = emptyList(); session++; active = true; status = "Connecting…" }
                                catch (_: Exception) { status = "Enter a valid HTTPS origin, topic and 64-character token" }
                            }
                        }, enabled = active || loggingIn || (!sending && !vaultBusy), modifier = Modifier.fillMaxWidth()) { Text(if (active || loggingIn) "Disconnect" else if (passwordMode) "Sign in" else "Connect") }
                        Text("Session data clears on leaving the foreground. No background delivery.", style = MaterialTheme.typography.bodySmall)
                        if (active && !sessionToken && grants.isNotEmpty()) {
                            OutlinedButton(enabled = !vaultBusy && !sending, onClick = {
                                val savedOrigin = origin
                                val savedTopics = topic
                                val savedToken = token
                                vaultBusy = true
                                scope.launch {
                                    try {
                                        withContext(Dispatchers.IO) { vault.save(SavedConnection(savedOrigin, savedTopics, savedToken)) }
                                        vaultStatus = "Connection saved on this device"
                                    } catch (e: CancellationException) { throw e }
                                    catch (_: Exception) { vaultStatus = "Could not save connection" }
                                    finally { vaultBusy = false }
                                }
                            }) { Text("Remember access token") }
                        }
                        if (!active && !loggingIn) {
                            OutlinedButton(enabled = !vaultBusy && !sending, onClick = {
                                val generation = session
                                vaultBusy = true
                                scope.launch {
                                    try {
                                        val profile = withContext(Dispatchers.IO) { vault.load() }
                                        coroutineContext.ensureActive()
                                        if (generation == session) {
                                            passwordMode = false
                                            password = ""
                                            origin = profile.origin
                                            topic = profile.topics
                                            token = profile.token
                                            vaultStatus = "Saved connection loaded · tap Connect"
                                        }
                                    } catch (e: CancellationException) { throw e }
                                    catch (_: Exception) { vaultStatus = "No usable saved connection" }
                                    finally { vaultBusy = false }
                                }
                            }) { Text("Load saved connection") }
                        }
                        OutlinedButton(enabled = !vaultBusy, onClick = {
                            vaultBusy = true
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) { vault.forget() }
                                    vaultStatus = "Saved connection forgotten on this device"
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { vaultStatus = "Could not verify removal" }
                                finally { vaultBusy = false }
                            }
                        }) { Text("Forget saved connection") }
                        if (vaultStatus.isNotEmpty()) Text(vaultStatus, style = MaterialTheme.typography.bodySmall)
                        Text("Remember is optional and stores only a scoped access token, never your password or temporary account session. Forget does not revoke a server token.", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (active && grants.isNotEmpty()) item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Subscriptions", style = MaterialTheme.typography.titleLarge)
                        grants.forEach { grant ->
                            Text("${grant.topic} · " + when {
                                grant.read && grant.write -> "Read and publish"
                                grant.read -> "Read only"
                                else -> "Publish only"
                            })
                        }
                    }
                }
            }
            if (active && grants.any { it.write }) item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Publish", style = MaterialTheme.typography.titleLarge)
                        grants.filter { it.write }.forEach { grant ->
                            FilterChip(selected = publishTopic == grant.topic, onClick = { publishTopic = grant.topic },
                                label = { Text(grant.topic) }, enabled = !sending)
                        }
                        OutlinedTextField(title, { title = it.take(256) }, label = { Text("Title") }, enabled = !sending, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(message, { message = it.take(4096) }, label = { Text("Message") }, enabled = !sending, modifier = Modifier.fillMaxWidth())
                        Text("Priority $priority")
                        Slider(value = priority.toFloat(), onValueChange = { priority = it.toInt() }, valueRange = 1f..5f, steps = 3, enabled = !sending)
                        Button(enabled = !sending && publishTopic.isNotEmpty() && message.isNotBlank(), onClick = {
                            sending = true
                            val generation = session
                            val targetTopic = publishTopic
                            publishJob = scope.launch {
                                try {
                                    Protocol.publish(origin, targetTopic, token, title, message, priority)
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
            items(events, key = { "${it.topic}/${it.id}" }) { event ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(event.title.ifBlank { "Notification" }, style = MaterialTheme.typography.titleMedium)
                        Text(event.message)
                        Text("${event.topic} · Priority ${event.priority} · #${event.id}", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}
