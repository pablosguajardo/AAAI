package com.aaai.app

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

class LauncherActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Show setup only the first time
        if (SetupActivity.isSetupDone(this)) {
            val main = Intent(this, GithubSearchActivity::class.java)
            // Opened from Android Auto ("Open on phone"): pass the apps with updates so the list shows only those
            val ids = intent.getLongArrayExtra(GithubSearchActivity.EXTRA_UPDATE_IDS)
            if (ids != null && ids.isNotEmpty()) {
                main.putExtra(GithubSearchActivity.EXTRA_UPDATE_IDS, ids)
                // Recreate the list if it was already open, so it starts in "Updates" mode
                main.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(main)
        } else {
            startActivity(Intent(this, SetupActivity::class.java))
        }
        finish()
    }
}
