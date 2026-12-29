package dev.codex.hfutcampus

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/** The isolated test installation opens the regular campus-card app. */
class HuiXinCheckActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
