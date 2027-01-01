package com.aicode.feature.smali.di

import android.content.Context
import com.aicode.feature.smali.domain.AxmlPatchEngine
import com.aicode.feature.smali.domain.AxmlPatcher
import com.aicode.feature.smali.domain.SmaliArtifactStore
import com.aicode.feature.smali.domain.SmaliExporter
import com.aicode.feature.smali.domain.SmaliInputResolver
import com.aicode.feature.smali.domain.SmaliKeyProvider
import com.aicode.feature.smali.domain.SmaliPackageInfoReader
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Singleton

/**
 * 二期二进制 AXML 编辑的 DI 模块。复用一期 [SmaliModule] 已绑定的
 * 输入解析、签名密钥、包信息读取与导出服务；产物/备份独立落在 `axml-patch` 目录。
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class AxmlModule {

    @Binds
    @Singleton
    abstract fun bindAxmlPatcher(impl: AxmlPatchEngine): AxmlPatcher

    companion object {
        @Provides
        @Singleton
        fun provideAxmlPatchEngine(
            @ApplicationContext context: Context,
            inputResolver: SmaliInputResolver,
            keyProvider: SmaliKeyProvider,
            packageReader: SmaliPackageInfoReader,
            exporter: SmaliExporter
        ): AxmlPatchEngine = AxmlPatchEngine(
            filesDir = context.filesDir,
            inputResolver = inputResolver,
            keyProvider = keyProvider,
            packageReader = packageReader,
            exporter = exporter,
            store = SmaliArtifactStore(File(context.filesDir, "axml-patch"))
        )
    }
}
