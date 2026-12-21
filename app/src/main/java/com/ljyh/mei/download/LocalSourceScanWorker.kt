package com.ljyh.mei.download

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import timber.log.Timber

@EntryPoint
@InstallIn(SingletonComponent::class)
interface LocalSourceScanEntryPoint {
    fun localSourceRegistry(): LocalSourceRegistry
}

/**
 * Background ledger check: confirms downloaded files still exist and still parse, so a file
 * deleted outside the app does not keep winning local-first resolution.
 */
class LocalSourceScanWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val registry = EntryPointAccessors.fromApplication(
            applicationContext, LocalSourceScanEntryPoint::class.java,
        ).localSourceRegistry()
        return try {
            registry.scanAll()
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.tag("LocalSource").w("scan failed: %s", error.javaClass.simpleName)
            Result.retry()
        }
    }

    companion object {
        const val UNIQUE_STARTUP = "local_source_scan_startup"
        const val UNIQUE_PERIODIC = "local_source_scan_periodic"
    }
}
