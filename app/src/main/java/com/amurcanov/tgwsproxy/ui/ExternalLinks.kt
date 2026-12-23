package com.amurcanov.tgwsproxy.ui

import android.widget.Toast
import com.amurcanov.tgwsproxy.R
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri

fun openUrlInBrowser(context: Context, url: String) {
    try {
        val intent = Intent(Intent.ACTION_VIEW, url.toUri())
        context.startActivity(intent)
    } catch (error: RuntimeException) {
        if (error !is android.content.ActivityNotFoundException && error !is SecurityException) throw error
        Toast.makeText(context, R.string.client_open_failed, Toast.LENGTH_SHORT).show()
    }
}
