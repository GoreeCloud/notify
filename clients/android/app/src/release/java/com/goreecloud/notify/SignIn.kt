package com.goreecloud.notify

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.goreecloud.notify.data.Session

/** GoreeCloud Identity is not ready for apps yet (NOTIFY-004), so a release build cannot sign in. */
object SignIn {
    const val AVAILABLE = false
    const val LOCAL_TEST_SERVER = false

    fun refresh(@Suppress("UNUSED_PARAMETER") session: Session): Boolean = false

    @Composable
    fun Form(@Suppress("UNUSED_PARAMETER") token: TextFieldState, modifier: Modifier) =
        Text(stringResource(R.string.sign_in_unavailable), modifier)
}
