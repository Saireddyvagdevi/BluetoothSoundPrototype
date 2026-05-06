package com.example.bluetoothsoundprototype

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat

class NotificationActionReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_RESUME   = "com.example.ACTION_RESUME"
        const val ACTION_IGNORE   = "com.example.ACTION_IGNORE"
        const val ACTION_CONTINUE = "com.example.ACTION_CONTINUE"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val notificationId = intent.getIntExtra("notificationId", 1)

        when (intent.action) {

            // ▶️ "Resume Music" — abandon audio focus so music resumes
            ACTION_RESUME, ACTION_IGNORE -> {
                MainActivity.isMusicPausedBySystem = false

                // Tell MainActivity to release audio focus
                val resumeIntent = Intent(ACTION_RESUME)
                context.sendBroadcast(resumeIntent)

                NotificationManagerCompat.from(context).cancel(notificationId)
            }

            // ⏸️ "Keep Paused" — just dismiss the notification
            ACTION_CONTINUE -> {
                NotificationManagerCompat.from(context).cancel(notificationId)
            }
        }
    }
}