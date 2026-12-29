package com.example.core.data.datastore

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.Serializer
import androidx.datastore.dataStore
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import com.google.crypto.tink.streamingaead.StreamingAeadConfig
import com.google.crypto.tink.streamingaead.StreamingAeadKeyTemplates
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.serialization.json.Json
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

private const val KEYSET_NAME = "micam_tink_keyset"
private const val KEYSET_PREFS = "micam_tink_prefs"
private const val MASTER_KEY_URI = "android-keystore://micam_master_key"
private val ASSOCIATED_DATA = "micam_prefs_v1".toByteArray(StandardCharsets.UTF_8)

private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

class TinkPreferencesSerializer(
    private val streamingAead: StreamingAead?
) : Serializer<MiCamPreferences> {

    override val defaultValue: MiCamPreferences = MiCamPreferences()

    override suspend fun readFrom(input: InputStream): MiCamPreferences {
        return try {
            val rawBytes = if (streamingAead != null) {
                streamingAead.newDecryptingStream(input, ASSOCIATED_DATA).use { it.readBytes() }
            } else {
                input.readBytes()
            }
            if (rawBytes.isEmpty()) defaultValue
            else json.decodeFromString(MiCamPreferences.serializer(), rawBytes.toString(StandardCharsets.UTF_8))
        } catch (e: Exception) {
            throw CorruptionException("Failed to decrypt MiCam preferences", e)
        }
    }

    override suspend fun writeTo(t: MiCamPreferences, output: OutputStream) {
        val bytes = json.encodeToString(MiCamPreferences.serializer(), t).toByteArray(StandardCharsets.UTF_8)
        if (streamingAead != null) {
            streamingAead.newEncryptingStream(output, ASSOCIATED_DATA).use { it.write(bytes) }
        } else {
            output.write(bytes)
        }
    }
}

private val Context.internalPrefsStore: DataStore<MiCamPreferences> by dataStore(
    fileName = "micam_credentials.pb.enc",
    serializer = TinkPreferencesSerializer(null)
)

/**
 * Tink StreamingAead + Android Keystore encrypted DataStore wrapper for MiCam credentials & settings.
 * Strictly lazy: NEVER initializes Tink or performs disk I/O on the main thread during startup.
 */
class SecureCredentialsStore(context: Context) {

    private val appContext = context.applicationContext

    @Volatile
    private var hardwareEncryptedCached: Boolean = false

    private val streamingAead: StreamingAead? by lazy {
        runCatching {
            StreamingAeadConfig.register()
            AndroidKeysetManager.Builder()
                .withSharedPref(appContext, KEYSET_NAME, KEYSET_PREFS)
                .withKeyTemplate(StreamingAeadKeyTemplates.AES256_GCM_HKDF_4KB)
                .withMasterKeyUri(MASTER_KEY_URI)
                .build()
                .keysetHandle
                .getPrimitive(StreamingAead::class.java)
        }.getOrNull().also { hardwareEncryptedCached = it != null }
    }

    private val store: DataStore<MiCamPreferences> by lazy {
        runCatching {
            androidx.datastore.core.DataStoreFactory.create(
                serializer = TinkPreferencesSerializer(streamingAead),
                corruptionHandler = androidx.datastore.core.handlers.ReplaceFileCorruptionHandler { MiCamPreferences() },
                produceFile = { appContext.filesDir.resolve("micam_secure_prefs.tink") }
            )
        }.getOrElse { appContext.internalPrefsStore }
    }

    private val _prewarmed = kotlinx.coroutines.flow.MutableStateFlow<MiCamPreferences?>(null)
    val prewarmed: kotlinx.coroutines.flow.StateFlow<MiCamPreferences?> = _prewarmed

    val isHardwareEncrypted: Boolean
        get() = hardwareEncryptedCached

    val preferences: Flow<MiCamPreferences> by lazy {
        store.data.catch { err ->
            if (err is IOException) emit(MiCamPreferences()) else throw err
        }
    }

    /**
     * Initializes Tink + decrypts credentials into memory. Call strictly on `Dispatchers.IO`.
     */
    suspend fun prewarm(): MiCamPreferences {
        _prewarmed.value?.let { return it }
        val loaded = runCatching {
            store.data.catch { err ->
                if (err is IOException) emit(MiCamPreferences()) else throw err
            }.firstOrNull() ?: MiCamPreferences()
        }.getOrDefault(MiCamPreferences())
        _prewarmed.value = loaded
        return loaded
    }

    suspend fun update(transform: (MiCamPreferences) -> MiCamPreferences) {
        val updated = store.updateData(transform)
        _prewarmed.value = updated
    }
}
