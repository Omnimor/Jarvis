package app.jarvis.mobile.settings

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStoreFile
import app.jarvis.mobile.JLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.plus
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.OutputStream

/** Settings in `files/datastore/settings.json`. A corrupt file is replaced by the defaults. */
class SettingsStore(context: Context, scope: CoroutineScope) {

    private val store: DataStore<Settings> = DataStoreFactory.create(
        serializer = SettingsSerializer,
        corruptionHandler = ReplaceFileCorruptionHandler { error ->
            JLog.w("The settings file was unreadable and has been reset to the defaults", error)
            Settings()
        },
        scope = scope + Dispatchers.IO,
        produceFile = { context.dataStoreFile("settings.json") },
    )

    val flow: Flow<Settings> = store.data.map { it.sanitized() }

    /** The latest settings; the defaults until the file has been read. */
    val current: StateFlow<Settings> = flow.stateIn(scope, SharingStarted.Eagerly, Settings())

    /** The settings, waiting for the file to be read if it has not been yet. */
    suspend fun load(): Settings = flow.first()

    suspend fun update(transform: (Settings) -> Settings) {
        store.updateData { transform(it).sanitized() }
    }
}

object SettingsSerializer : Serializer<Settings> {
    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
        prettyPrint = true
    }

    override val defaultValue: Settings = Settings()

    override suspend fun readFrom(input: InputStream): Settings = decode(input.readBytes().decodeToString())

    override suspend fun writeTo(t: Settings, output: OutputStream) {
        output.write(json.encodeToString(Settings.serializer(), t).encodeToByteArray())
    }

    /** Parses settings JSON; throws [CorruptionException] if it is not valid. */
    fun decode(text: String): Settings = try {
        json.decodeFromString(Settings.serializer(), text).sanitized()
    } catch (e: SerializationException) {
        throw CorruptionException("settings.json is not valid", e)
    } catch (e: IllegalArgumentException) {
        throw CorruptionException("settings.json is not valid", e)
    }
}
