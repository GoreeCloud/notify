package com.goreecloud.notify.signin

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.goreecloud.notify.MainActivity

/** The browser comes back here. Brings the app to the front and closes the browser tab above it. */
class SignInReturnActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(
            Intent(this, MainActivity::class.java).setAction(MainActivity.SIGNED_IN).setData(intent.data)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
    }
}
