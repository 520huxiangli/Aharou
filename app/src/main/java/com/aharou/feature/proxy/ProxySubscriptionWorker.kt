package com.aharou.feature.proxy

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

class ProxySubscriptionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString(PROFILE_ID) ?: return Result.failure()
        return try {
            val entry = EntryPointAccessors.fromApplication(applicationContext, ProxySubscriptionEntryPoint::class.java)
            entry.proxyProfileStore().refreshScheduled(id)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (runAttemptCount == 0) Result.retry() else Result.failure()
        }
    }

    internal companion object {
        private const val PROFILE_ID = "profile_id"

        fun schedule(context: Context, id: String, hours: Int) {
            val work = WorkManager.getInstance(context)
            val name = "proxy-subscription-$id"
            val operation = if (hours == 0) {
                work.cancelUniqueWork(name)
            } else {
                val request = PeriodicWorkRequestBuilder<ProxySubscriptionWorker>(hours.toLong(), TimeUnit.HOURS)
                    .setInitialDelay(hours.toLong(), TimeUnit.HOURS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setInputData(workDataOf(PROFILE_ID to id))
                    .build()
                work.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, request)
            }
            operation.result.get()
        }
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface ProxySubscriptionEntryPoint {
    fun proxyProfileStore(): ProxyProfileStore
}
