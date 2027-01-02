package com.aicode.feature.yucapture.di

import android.content.Context
import com.aicode.feature.yucapture.domain.AndroidYuCapturePackageProbe
import com.aicode.feature.yucapture.domain.YuCaptureConfigStore
import com.aicode.feature.yucapture.domain.YuCaptureMcpClient
import com.aicode.feature.yucapture.domain.YuCapturePackageProbe
import com.aicode.feature.yucapture.domain.YuCaptureSettingsRepository
import com.aicode.feature.yucapture.domain.YuCaptureTransport
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import okhttp3.OkHttpClient
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class YuCaptureModule {
    @Binds
    @Singleton
    abstract fun packageProbe(impl: AndroidYuCapturePackageProbe): YuCapturePackageProbe

    @Binds
    @Singleton
    abstract fun configStore(impl: YuCaptureSettingsRepository): YuCaptureConfigStore

    companion object {
        @Provides
        @Singleton
        fun packageProbe(@ApplicationContext context: Context): AndroidYuCapturePackageProbe =
            AndroidYuCapturePackageProbe(context)

        @Provides
        @Singleton
        fun configStore(@ApplicationContext context: Context): YuCaptureSettingsRepository =
            YuCaptureSettingsRepository(context)

        @Provides
        @Singleton
        fun transport(
            http: OkHttpClient,
            configStore: YuCaptureConfigStore
        ): YuCaptureTransport = YuCaptureMcpClient(http) { configStore.current() }
    }
}
