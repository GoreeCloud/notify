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
    var sending by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var priority by remember { mutableIntStateOf(3) }
    var events by remember { mutableStateOf<List<Event>>(emptyList()) }
    var status by remember { mutableStateOf("Connect to your independent Notify server") }
    val scope = rememberCoroutineScope()
    LaunchedEffect(active) {
        if (active) {
            var cursor: Long? = null
            try {
                while (true) {
                    val batch = Protocol.read(origin, topic, token, cursor)
                    cursor = batch.cursor
                    events = (batch.events.asReversed() + events).take(100)
                    status = "Connected · $topic"
                }
            } catch (e: CancellationException) { throw e }
            catch (e: ProtocolFailure) {
                status = if (e.status == 410) "History gap: reconnect to load retained messages" else "Connection stopped · HTTP ${e.status}"
                active = false
            } catch (_: Exception) { status = "Connection stopped · check HTTPS and server"; active = false }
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
                        OutlinedTextField(origin, { origin = it }, label = { Text("HTTPS server origin") }, enabled = !active && !sending, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(topic, { topic = it }, label = { Text("Topic") }, enabled = !active && !sending, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(token, { token = it }, label = { Text("Access token") }, visualTransformation = PasswordVisualTransformation(), enabled = !active && !sending, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Button(onClick = {
                            if (active) { active = false; token = ""; events = emptyList(); status = "Disconnected" }
                            else {
                                try { Protocol.endpoint(origin, topic); require(Protocol.validToken(token)); events = emptyList(); active = true; status = "Connecting…" }
                                catch (_: Exception) { status = "Enter a valid HTTPS origin, topic and 64-character token" }
                            }
                        }, enabled = !sending, modifier = Modifier.fillMaxWidth()) { Text(if (active) "Disconnect" else "Connect") }
                        Text("Credentials and inbox are session-only. No background delivery.", style = MaterialTheme.typography.bodySmall)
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
                            scope.launch {
                                try { Protocol.publish(origin, topic, token, title, message, priority); title = ""; message = ""; status = "Published" }
                                catch (e: CancellationException) { throw e }
                                catch (_: Exception) { status = "Publish failed or outcome uncertain; do not retry automatically" }
                                finally { sending = false }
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
