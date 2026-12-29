package com.aharou.feature.agent.domain.suggestion

import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.aharou.core.util.FileLogger
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@EntryPoint
@InstallIn(SingletonComponent::class)
interface CareEntryPoint {
    fun delivery(): CareDelivery
}

class CareWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        val delivery = EntryPointAccessors.fromApplication(applicationContext, CareEntryPoint::class.java).delivery()
        gate.withLock { delivery.check() }
        Result.success()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        FileLogger.w("Care", "提醒检查失败：${e.javaClass.simpleName}")
        Result.retry()
    }

    companion object {
        private val gate = Mutex()
        @Volatile internal var foregroundSince = 0L
        internal fun ledger(context: Context) = context.getSharedPreferences("care_delivery", Context.MODE_PRIVATE)

        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork("care.periodic", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<CareWorker>(15, TimeUnit.MINUTES).build())
            CoroutineScope(Dispatchers.Main.immediate).launch {
                ProcessLifecycleOwner.get().lifecycle.currentStateFlow.collect { state ->
                    if (!state.isAtLeast(Lifecycle.State.STARTED)) foregroundSince = 0L
                    else if (foregroundSince == 0L) foregroundSince = SystemClock.elapsedRealtime()
                }
            }
        }

        fun checkSoon(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork("care.open", ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<CareWorker>().setInitialDelay(15, TimeUnit.SECONDS).build())
        }

        fun rememberChat(context: Context, session: String?, root: String?) {
            if (session.isNullOrBlank() || root.isNullOrBlank() || session.startsWith("im-")) return
            val prefs = ledger(context)
            // 不按会话更新时间挑选，后台任务写入也会改变更新时间。
            prefs.edit().putString("session", session).putString("root", root).apply()
            checkSoon(context)
        }
    }
}
