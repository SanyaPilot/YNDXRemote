package com.sanyapilot.yandexstation_controller.login_screen

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.snackbar.Snackbar
import com.sanyapilot.yandexstation_controller.R
import com.sanyapilot.yandexstation_controller.main_screen.TOKEN_INVALID

class LoginActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_login)

        findViewById<Button>(R.id.loginYandexButton).setOnClickListener {
            startActivity(Intent(this, PassportActivity::class.java))
        }
        findViewById<Button>(R.id.githubButton).setOnClickListener {
            openLink("https://github.com/SanyaPilot/YNDXRemote")
        }
        findViewById<Button>(R.id.telegramButton).setOnClickListener {
            openLink("https://t.me/yndxremote_updates")
        }
        if (intent.getBooleanExtra(TOKEN_INVALID, false)) {
            Snackbar.make(findViewById(R.id.loginLayout), R.string.loginXTokenFailed, Snackbar.LENGTH_LONG).show()
        }
    }

    private fun openLink(link: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
        } catch (_: android.content.ActivityNotFoundException) {
            Snackbar.make(findViewById(R.id.loginLayout), R.string.noBrowser, Snackbar.LENGTH_LONG).show()
        }
    }
}
