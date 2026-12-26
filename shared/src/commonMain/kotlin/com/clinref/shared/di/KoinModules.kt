package com.clinref.shared.di

import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.clinref.app.data.AssetDao
import com.clinref.app.data.ContentDao
import com.clinref.app.data.DatabaseManager
import com.clinref.app.data.EmbeddingDao
import com.clinref.app.data.MedicalDatabaseTools
import com.clinref.app.data.SearchDao
import com.clinref.app.data.TocDao
import com.clinref.app.data.local.AppDatabase
import com.clinref.app.data.pathways.PathwayDao
import com.clinref.app.domain.ai.KoogAgentFactory
import com.clinref.app.domain.ai.ReliabilityManager
import com.clinref.app.domain.ai.SecureLogger
import com.clinref.app.domain.ai.StreamingManager
import com.clinref.app.domain.embeddings.NoOpQueryEmbedder
import com.clinref.app.domain.embeddings.QueryEmbedder
import com.clinref.app.domain.embeddings.SemanticRetrievalService
import com.clinref.app.repository.AssetRepository
import com.clinref.app.repository.ContentRepository
import com.clinref.app.repository.ConversationRepository
import com.clinref.app.repository.FavoriteRepository
import com.clinref.app.repository.HistoryRepository
import com.clinref.app.repository.PathwayRepository
import com.clinref.app.repository.ReadingPositionRepository
import com.clinref.app.repository.SearchRepository
import com.clinref.app.repository.TocRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.core.module.Module
import org.koin.dsl.module

val commonDatabaseModule: Module = module {
    single<SQLiteDriver> { BundledSQLiteDriver() }
    single { DatabaseManager(driver = get()) }
    single { SearchDao(dbManager = get()) }
    single { TocDao(dbManager = get()) }
    single { ContentDao(dbManager = get()) }
    single { AssetDao(dbManager = get()) }
    single { PathwayDao(dbManager = get()) }
    single { EmbeddingDao(dbManager = get()) }

    single { get<AppDatabase>().conversationDao() }
    single { get<AppDatabase>().messageDao() }
    single { get<AppDatabase>().historyDao() }
    single { get<AppDatabase>().favoriteDao() }
    single { get<AppDatabase>().readingPositionDao() }
}

val commonRepositoryModule: Module = module {
    single { SearchRepository(searchDao = get()) }
    single { TocRepository(tocDao = get()) }
    single { ContentRepository(contentDao = get(), searchDao = get()) }
    single { AssetRepository(assetDao = get()) }
    single { PathwayRepository(pathwayDao = get()) }
    single { ConversationRepository(conversationDao = get(), messageDao = get()) }
    single { HistoryRepository(historyDao = get()) }
    single { FavoriteRepository(favoriteDao = get()) }
    single {
        ReadingPositionRepository(
            dao = get(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        )
    }
}

val commonAiModule: Module = module {
    single { StreamingManager() }
    single { ReliabilityManager() }
    single { SecureLogger() }
    single {
        MedicalDatabaseTools(
            searchRepository = get(),
            contentRepository = get(),
            assetRepository = get()
        )
    }
    single {
        KoogAgentFactory(
            securePreferences = get(),
            secureLogger = get()
        )
    }
    single {
        SemanticRetrievalService(
            embeddingDao = get(),
            queryEmbedder = getOrNull<QueryEmbedder>() ?: NoOpQueryEmbedder
        )
    }
    single {
        com.clinref.app.domain.ai.ClinicalOrchestrator(
            medicalDatabaseTools = get(),
            secureLogger = get(),
            semanticRetrievalService = get()
        )
    }
    single {
        com.clinref.app.domain.ai.ChatExecutionManager(
            conversationRepository = get(),
            koogAgentFactory = get(),
            clinicalOrchestrator = get(),
            streamingManager = get(),
            reliabilityManager = get(),
            securePreferences = get(),
            secureLogger = get(),
            backgroundExecutionBridge = getOrNull()
        )
    }
}

val commonViewModelModule: Module = module {
    factory { com.clinref.app.ui.search.SearchViewModel(get(), semanticRetrievalService = getOrNull()) }
    factory { com.clinref.app.ui.toc.TocViewModel(get()) }
    factory { com.clinref.app.ui.history.HistoryViewModel(get()) }
    factory { com.clinref.app.ui.favorites.FavoritesViewModel(get()) }
    factory { com.clinref.app.ui.conversations.ConversationListViewModel(get()) }
    factory { com.clinref.app.ui.setup.SetupViewModel(get()) }
    factory { com.clinref.app.ui.content.GraphicViewModel(get()) }
    factory { com.clinref.app.ui.content.ContentViewModel(get(), get(), get(), get(), pathwayRepository = get(), semanticRetrievalService = getOrNull()) }
    factory { com.clinref.app.ui.settings.SettingsViewModel(get(), get(), get(), embeddingDao = getOrNull()) }
    factory { com.clinref.app.ui.pathways.PathwayBrowserViewModel(get()) }
    factory { com.clinref.app.ui.pathways.PathwayViewerViewModel(get()) }
    factory {
        com.clinref.app.ui.chat.ChatViewModel(
            conversationRepository = get(),
            contentRepository = get(),
            streamingManager = get(),
            securePreferences = get(),
            chatExecutionManager = get()
        )
    }
}

val commonModules: List<Module> = listOf(
    commonDatabaseModule,
    commonRepositoryModule,
    commonAiModule,
    commonViewModelModule
)
