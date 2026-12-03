package com.phoshdroid.app.debug

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/** Keeps the diagnostic UID active without launching or selecting a guest. */
class GuestMigrationFixtureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(TextView(this).apply {
            text = "Testing the desktop update on a separate copy.\nYour installed desktop is preserved."
            gravity = Gravity.CENTER
            textSize = 20f
            setPadding(32, 32, 32, 32)
        })
    }
}
