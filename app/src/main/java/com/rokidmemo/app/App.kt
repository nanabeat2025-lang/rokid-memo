package com.rokidmemo.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_REC, "상시 기록", NotificationManager.IMPORTANCE_LOW)
        )
        SummaryWorker.schedule(this)
    }

    companion object {
        const val CHANNEL_REC = "recording"
    }
}

/**
 * 3시간마다: 쌓인 문장을 중간 메모로 정리하고, 지난 사흘 중 요약이 없는 날을 요약한다.
 */
class SummaryWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val brain = Brain(applicationContext)
        if (!brain.llm.configured) return Result.success()
        val db = MemoryDb.get(applicationContext)
        return try {
            brain.flushNotes(force = false)
            for (n in 1..3) {
                val day = MemoryDb.daysAgo(n)
                val (from, to) = MemoryDb.dayRange(day) ?: continue
                if (db.getSummary(day) != null) continue
                // 지난날의 남은 문장까지 정리한 뒤 요약
                if (db.countUtterances(from, to) == 0) continue
                brain.flushNotes(force = true)
                if (db.notesBetween(from, to).isNotEmpty()) brain.summarizeDay(day)
            }
            Result.success()
        } catch (e: Exception) {
            MemoHub.log("자동 요약 실패: ${e.message}")
            Result.retry()
        }
    }

    companion object {
        fun schedule(ctx: Context) {
            val req = PeriodicWorkRequestBuilder<SummaryWorker>(3, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(ctx)
                .enqueueUniquePeriodicWork("daily-summary", ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }
}
