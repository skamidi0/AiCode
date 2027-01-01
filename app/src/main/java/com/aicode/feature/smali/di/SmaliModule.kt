package com.aicode.feature.smali.di

import android.content.Context
import com.aicode.feature.smali.data.AndroidSmaliArtifactCleaner
import com.aicode.feature.smali.data.AndroidSmaliExporter
import com.aicode.feature.smali.data.AndroidSmaliInputResolver
import com.aicode.feature.smali.data.AndroidSmaliKeyProvider
import com.aicode.feature.smali.data.AndroidPackageInfoReader
import com.aicode.feature.smali.domain.SmaliArtifactCleaner
import com.aicode.feature.smali.domain.SmaliArtifactStore
import com.aicode.feature.smali.domain.SmaliExporter
import com.aicode.feature.smali.domain.SmaliInputResolver
import com.aicode.feature.smali.domain.SmaliKeyProvider
import com.aicode.feature.smali.domain.SmaliPackageInfoReader
import com.aicode.feature.smali.domain.SmaliPatchEngine
import com.aicode.feature.smali.domain.SmaliPatcher
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class SmaliModule {

    @Binds
    @Singleton
    abstract fun bindInputResolver(impl: AndroidSmaliInputResolver): SmaliInputResolver

    @Binds
    @Singleton
    abstract fun bindKeyProvider(impl: AndroidSmaliKeyProvider): SmaliKeyProvider

    @Binds
    @Singleton
    abstract fun bindPackageReader(impl: AndroidPackageInfoReader): SmaliPackageInfoReader

    @Binds
    @Singleton
    abstract fun bindExporter(impl: AndroidSmaliExporter): SmaliExporter

    @Binds
    @Singleton
    abstract fun bindCleaner(impl: AndroidSmaliArtifactCleaner): SmaliArtifactCleaner

    @Binds
    @Singleton
    abstract fun bindPatcher(impl: SmaliPatchEngine): SmaliPatcher

    companion object {
        @Provides
        @Singleton
        fun provideSmaliPatchEngine(
            @ApplicationContext context: Context,
            inputResolver: SmaliInputResolver,
            keyProvider: SmaliKeyProvider,
            packageReader: SmaliPackageInfoReader,
            exporter: SmaliExporter
        ): SmaliPatchEngine = SmaliPatchEngine(
            filesDir = context.filesDir,
            inputResolver = inputResolver,
            keyProvider = keyProvider,
            packageReader = packageReader,
            exporter = exporter,
            store = SmaliArtifactStore(File(context.filesDir, "smali-patch"))
        )
    }
}
