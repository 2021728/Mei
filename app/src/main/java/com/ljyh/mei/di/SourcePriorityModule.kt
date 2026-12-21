package com.ljyh.mei.di

import com.ljyh.mei.playback.source.LxGroupSourceProvider
import com.ljyh.mei.playback.source.NetEaseSourceProvider
import com.ljyh.mei.playback.source.PrioritySourceResolver
import com.ljyh.mei.playback.source.SourceEntry
import com.ljyh.mei.playback.source.SourcePriorityConfigStore
import com.ljyh.mei.playback.source.UnblockSourceProvider
import com.ljyh.mei.playback.source.quota.QuotaGate
import com.ljyh.mei.playback.source.quota.SlidingWindowQuotaGate
import com.ljyh.mei.playback.source.quota.SourceQuotaConfigStore
import com.ljyh.mei.playback.source.quota.SourceQuotaRulesSource
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object SourcePriorityModule {

    @Singleton
    @Provides
    fun providePrioritySourceResolver(
        netEase: NetEaseSourceProvider,
        lxGroup: LxGroupSourceProvider,
        unblock: UnblockSourceProvider,
        config: SourcePriorityConfigStore,
        quota: QuotaGate,
    ): PrioritySourceResolver = PrioritySourceResolver(
        mapOf(
            SourceEntry.NetEase to netEase,
            SourceEntry.LxGroup to lxGroup,
            SourceEntry.Unblock to unblock,
        ),
        config,
        quota,
    )

    @Provides
    fun provideQuotaRulesSource(store: SourceQuotaConfigStore): SourceQuotaRulesSource = store

    @Singleton
    @Provides
    fun provideQuotaGate(gate: SlidingWindowQuotaGate): QuotaGate = gate
}
