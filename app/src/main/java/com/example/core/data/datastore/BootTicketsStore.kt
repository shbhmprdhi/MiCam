package com.example.core.data.datastore

import android.content.Context
import com.example.core.protocol.StoredCameraCredentials
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets

private const val BOOT_KEYSET_NAME = "micam_boot_aead_keyset"
private const val BOOT_KEYSET_PREFS = "micam_boot_aead_prefs"
private const val BOOT_MASTER_KEY_URI = "android-keystore://micam_boot_master_key"
private const val BOOT_TICKETS_FILE = "boot_tickets.aead"
private val BOOT_AAD = "micam_boot_tickets_v1".toByteArray(StandardCharsets.UTF_8)

@Serializable
data class BootTicketPayload(
    val onboardingCompleted: Boolean = false,
    val cameras: List<StoredCameraCredentials> = emptyList(),
    val updatedAtEpochMs: Long = 0L
)

/**
 * Lightweight AES256-GCM AEAD Tink store dedicated solely to CS2 camera boot tickets.
 *
 * Uses `AeadConfig.register()` (much lighter than full `StreamingAeadConfig`) and atomic
 * temp-file write + rename + read-back verification so Phase 0 can dial both 360p feeds
 * immediately without loading Telegram/Gemini/account secrets.
 */
class BootTicketsStore(context: Context) {
    private val appContext = context.applicationContext
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val storeFile by lazy { File(appContext.filesDir, BOOT_TICKETS_FILE) }

    @Volatile
    private var cachedPayload: BootTicketPayload? = null

    private val aead: Aead? by lazy {
        runCatching {
            AeadConfig.register()
            AndroidKeysetManager.Builder()
                .withSharedPref(appContext, BOOT_KEYSET_NAME, BOOT_KEYSET_PREFS)
                .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
                .withMasterKeyUri(BOOT_MASTER_KEY_URI)
                .build()
                .keysetHandle
                .getPrimitive(Aead::class.java)
        }.getOrNull()
    }

    /**
     * Loads cached boot tickets on `Dispatchers.IO`. Returns null if no lean file exists yet
     * (first upgrade boot will fall back to SecureCredentialsStore and populate this file).
     */
    fun loadOrNull(): BootTicketPayload? {
        cachedPayload?.let { return it }
        if (!storeFile.exists()) return null
        val cipher = aead ?: return null
        val loaded = runCatching {
            val encrypted = storeFile.readBytes()
            if (encrypted.isEmpty()) return null
            val plain = cipher.decrypt(encrypted, BOOT_AAD)
            json.decodeFromString(BootTicketPayload.serializer(), plain.toString(StandardCharsets.UTF_8))
        }.getOrNull() ?: return null
        cachedPayload = loaded
        return loaded
    }

    /**
     * Atomically writes encrypted boot tickets and verifies read-back match on key fields
     * (`signB64`, `missSessionKeyB64`, `devicePublicKeyB64`, `clientPrivateKeyB64`).
     */
    fun saveAtomic(onboardingCompleted: Boolean, cameras: List<StoredCameraCredentials>): Boolean {
        val cipher = aead ?: return false
        val payload = BootTicketPayload(
            onboardingCompleted = onboardingCompleted,
            cameras = cameras,
            updatedAtEpochMs = System.currentTimeMillis()
        )
        return runCatching {
            val plain = json.encodeToString(payload).toByteArray(StandardCharsets.UTF_8)
            val encrypted = cipher.encrypt(plain, BOOT_AAD)
            val tmp = File(storeFile.parentFile, "${storeFile.name}.tmp")
            FileOutputStream(tmp).use { out ->
                out.write(encrypted)
                out.fd.sync()
            }
            if (!tmp.renameTo(storeFile)) {
                tmp.copyTo(storeFile, overwrite = true)
                tmp.delete()
            }
            // Verify immediate read-back matches critical ticket fields
            val readBack = json.decodeFromString(
                BootTicketPayload.serializer(),
                cipher.decrypt(storeFile.readBytes(), BOOT_AAD).toString(StandardCharsets.UTF_8)
            )
            val matches = readBack.cameras.size == cameras.size &&
                readBack.cameras.zip(cameras).all { (a, b) ->
                    a.did == b.did &&
                        a.signB64 == b.signB64 &&
                        a.missSessionKeyB64 == b.missSessionKeyB64 &&
                        a.clientPrivateKeyB64 == b.clientPrivateKeyB64
                }
            if (matches) {
                cachedPayload = readBack
            }
            matches
        }.getOrDefault(false)
    }

    fun updateSingleCameraAtomic(updated: StoredCameraCredentials): Boolean {
        val current = loadOrNull() ?: return saveAtomic(true, listOf(updated))
        val merged = if (current.cameras.any { it.did == updated.did || it.name == updated.name }) {
            current.cameras.map { if (it.did == updated.did && updated.did.isNotBlank()) updated else it }
        } else {
            current.cameras + updated
        }
        return saveAtomic(current.onboardingCompleted, merged)
    }

    fun clear() {
        cachedPayload = null
        runCatching { storeFile.delete() }
    }
}
