package com.clinref.app.di

import android.content.Context
import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.clinref.app.data.DatabaseManager
import com.clinref.app.data.local.AppDatabase
import com.clinref.app.data.secure.SecurePreferences
import com.clinref.app.domain.ai.BackgroundExecutionBridge
import com.clinref.app.domain.embeddings.QueryEmbedder
import com.clinref.app.domain.embeddings.createLocalQueryEmbedder
import com.clinref.app.service.AndroidBackgroundExecutionBridge
import com.clinref.shared.secure.SecurePreferences as ISecurePreferences
import org.koin.dsl.module

val androidPlatformModule = module {
    single<AppDatabase> {
        val context: Context = get()
        val dbFile = context.getDatabasePath("clinref_ai.db")
        Room.databaseBuilder(
            context,
            AppDatabase::class.java,
            dbFile.absolutePath
        )
            .setDriver(BundledSQLiteDriver())
            .fallbackToDestructiveMigration(dropAllTables = true)
            .build()
    }

    single<ISecurePreferences> {
        SecurePreferences(context = get())
    }

    single<BackgroundExecutionBridge> {
        AndroidBackgroundExecutionBridge(context = get())
    }

    single<QueryEmbedder> {
        val context: Context = get()
        val dbDir = getOrNull<DatabaseManager>()?.getDatabaseDirectory()
        val candidates = buildList {
            add(java.io.File(context.filesDir, "models/embeddinggemma-2-text-270m.litertlm"))
            if (!dbDir.isNullOrBlank()) {
                add(java.io.File(dbDir, "models/embeddinggemma-2-text-270m.litertlm"))
                add(java.io.File(dbDir, "embeddinggemma-2-text-270m.litertlm"))
            }
        }
        val modelFile = candidates.firstOrNull { it.exists() && it.isFile }
        createLocalQueryEmbedder(
            modelPath = modelFile?.absolutePath,
            maxSeqLen = 512,
            threads = 4
        )
    }
}
