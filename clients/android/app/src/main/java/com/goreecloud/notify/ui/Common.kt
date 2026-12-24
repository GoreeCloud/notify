package com.goreecloud.notify.ui

import android.text.format.DateUtils
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.goreecloud.notify.R
import com.goreecloud.notify.net.Refusal
import com.goreecloud.notify.net.RefusedException
import com.goreecloud.ui.material3.GoreeButtonVariant
import com.goreecloud.ui.material3.GoreeExpressiveButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.Instant

/** What a screen that asks the server is showing. */
sealed interface Loaded<out T> {
    data object Loading : Loaded<Nothing>
    data class Ready<T>(val value: T) : Loaded<T>
    data class Failed(@param:StringRes val message: Int) : Loaded<Nothing>
}

suspend fun <T> ask(block: () -> T): Loaded<T> = withContext(Dispatchers.IO) {
    try {
        Loaded.Ready(block())
    } catch (e: IOException) {
        Loaded.Failed(explain(e))
    }
}

@StringRes
fun explain(e: IOException): Int = when ((e as? RefusedException)?.refusal) {
    null, Refusal.Unavailable -> R.string.error_unreachable
    Refusal.SignedOut -> R.string.error_signed_out
    Refusal.NotAllowed -> R.string.error_not_allowed
    Refusal.TooManyDevices -> R.string.error_too_many
    Refusal.Invalid -> R.string.error_invalid
    Refusal.DeviceRemoved, Refusal.Unexpected -> R.string.error_unexpected
}

@Composable
fun ago(time: Instant): String {
    val now = System.currentTimeMillis()
    // Also covers a server clock that runs slightly ahead.
    return if (now - time.toEpochMilli() < DateUtils.MINUTE_IN_MILLIS) stringResource(R.string.just_now)
    else DateUtils.getRelativeTimeSpanString(time.toEpochMilli(), now, DateUtils.MINUTE_IN_MILLIS).toString()
}

@Composable
fun Glyph(@DrawableRes icon: Int, tint: Color = MaterialTheme.colorScheme.onSurfaceVariant, description: String? = null) =
    Icon(painterResource(icon), description, Modifier.size(24.dp), tint)

@Composable
fun ScreenTitle(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)

/** One thing to fix, in one line, with the action next to it. */
@Composable
fun Attention(text: String, action: String, onAction: () -> Unit) = Row(
    Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 24.dp, end = 12.dp),
    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
) {
    Glyph(R.drawable.gc_keyline_rounded_stroke_triangle_alert, com.goreecloud.ui.material3.GoreeCloudTheme.colors.warning)
    Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
    GoreeExpressiveButton(action, onAction, variant = GoreeButtonVariant.Quiet)
}

@Composable
fun Empty(title: String, help: String, action: String? = null, onAction: () -> Unit = {}) = Column(
    Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 48.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
) {
    Text(title, style = MaterialTheme.typography.titleLarge)
    Text(help, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (action != null) GoreeExpressiveButton(action, onAction, Modifier.padding(top = 8.dp), GoreeButtonVariant.Tonal)
}

@Composable
fun Busy() = Row(Modifier.fillMaxWidth().padding(48.dp), horizontalArrangement = Arrangement.Center) { CircularProgressIndicator() }

@Composable
fun Problem(@StringRes message: Int, onRetry: () -> Unit) =
    Attention(stringResource(message), stringResource(R.string.retry), onRetry)
