package tachiyomi.data.source

import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import kotlinx.coroutines.flow.Flow
import tachiyomi.data.Database
import tachiyomi.data.subscribeToList
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.repository.StubSourceRepository

class StubSourceRepositoryImpl(
    private val database: Database,
) : StubSourceRepository {

    override fun subscribeAll(): Flow<List<StubSource>> {
        return database.sourceQueries.findAll(::mapStubSource).subscribeToList()
    }

    override suspend fun getStubSource(id: Long): StubSource? {
        return database.sourceQueries.findOne(id, ::mapStubSource).awaitAsOneOrNull()
    }

    override suspend fun upsertStubSource(id: Long, lang: String, name: String, isNovel: Boolean, isJs: Boolean) {
        database.sourceQueries.upsert(id = id, name = name, language = lang, isNovel = isNovel, isJs = isJs)
    }

    private fun mapStubSource(
        id: Long,
        name: String,
        language: String,
        isNovel: Boolean,
        isJs: Boolean,
    ): StubSource = StubSource(
        id = id,
        lang = language,
        name = name,
        isNovelSource = isNovel,
        isJsSource = isJs,
    )
}
