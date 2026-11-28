package com.hsissa.zentra

import android.app.Application
import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.hsissa.zentra.service.MindfulnessWorker
import com.hsissa.zentra.util.NotificationHelper
import dagger.hilt.android.HiltAndroidApp
import java.util.concurrent.TimeUnit

@HiltAndroidApp
class ZentraApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.createNotificationChannel(this)
        scheduleMindfulnessCheck(this)
    }

    companion object {
        private const val MINDFULNESS_WORK_NAME = "MindfulnessCheck"

        fun scheduleMindfulnessCheck(context: Context) {
            val mindfulnessWorkRequest = PeriodicWorkRequestBuilder<MindfulnessWorker>(
                15, TimeUnit.MINUTES
            ).build()

            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                MINDFULNESS_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                mindfulnessWorkRequest
            )
        }
    }
}
