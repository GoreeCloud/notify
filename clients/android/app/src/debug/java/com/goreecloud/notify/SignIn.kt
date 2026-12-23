package com.goreecloud.notify

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.goreecloud.notify.data.Session

/** Development builds only: a pasted access token for a test server. Never part of a release build. */
object SignIn {
    const val AVAILABLE = true
    const val LOCAL_TEST_SERVER = true

    /** A test token cannot be renewed. */
    fun refresh(@Suppress("UNUSED_PARAMETER") session: Session): Boolean = false

    @Composable
    fun Form(token: TextFieldState, modifier: Modifier) = OutlinedSecureTextField(
        state = token, modifier = modifier.testTag("token"),
        label = { Text(stringResource(R.string.test_token)) }, supportingText = { Text(stringResource(R.string.test_token_help)) },
    )
}
