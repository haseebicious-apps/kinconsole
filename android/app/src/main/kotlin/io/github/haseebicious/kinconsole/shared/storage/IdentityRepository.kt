package io.github.haseebicious.kinconsole.shared.storage

import android.content.Context
import android.os.Build
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.github.haseebicious.kinconsole.protocol.DeviceIdentityKeyPair
import io.github.haseebicious.kinconsole.protocol.PairingCrypto
import io.github.haseebicious.kinconsole.protocol.PairingQrPayload
import io.github.haseebicious.kinconsole.protocol.ProtocolJson
import io.github.haseebicious.kinconsole.shared.crypto.KeystoreVault
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.security.MessageDigest
import java.util.Base64

private val Context.kinDataStore by preferencesDataStore(name = "kinconsole_prefs")

@Serializable
data class PairedDeviceRecord(
    val deviceId: String,
    val deviceName: String,
    val pubkeyB64: String,
)

data class PairingConfig(
    val brokerWss: String = "",
    val householdId: String = "",
    val deviceName: String = Build.MODEL ?: "Android Device",
    val parentPubkey: String = "",
    val hotspotCertSha256: String = "",
    val hotspotPort: Int = 8443,
    val localDirectHost: String = "",
    val enrolled: Boolean = false,
    val pendingEnrollmentToken: String = "",
    val launcherHidden: Boolean = false,
    val parentPinHash: String = "",
) {
    val hasRealCloudBroker: Boolean
        get() = brokerWss.startsWith("wss://") && !brokerWss.contains("example.com", ignoreCase = true)

    val isConfigured: Boolean
        get() = householdId.isNotBlank() && (hasRealCloudBroker || hotspotCertSha256.length == 64)
}

class IdentityRepository(private val context: Context) {
    private object Keys {
        val PUB_KEY = stringPreferencesKey("ed25519_pub_b64")
        val PRIV_KEY_ENC = stringPreferencesKey("ed25519_priv_enc")
        val HOTSPOT_P12_ENC = stringPreferencesKey("hotspot_p12_enc")
        val HOTSPOT_SHA256 = stringPreferencesKey("hotspot_cert_sha256")
        val HOTSPOT_SECRET_ENC = stringPreferencesKey("hotspot_enroll_secret_enc")

        val BROKER_WSS = stringPreferencesKey("broker_wss")
        val HOUSEHOLD_ID = stringPreferencesKey("household_id")
        val DEVICE_NAME = stringPreferencesKey("device_name")
        val PARENT_PUBKEY = stringPreferencesKey("parent_pubkey")
        val HOTSPOT_PORT = intPreferencesKey("hotspot_port")
        val LOCAL_DIRECT_HOST = stringPreferencesKey("local_direct_host")
        val ENROLLED = booleanPreferencesKey("enrolled")
        val PENDING_ENROLL_TOKEN = stringPreferencesKey("pending_enroll_token")
        val LAUNCHER_HIDDEN = booleanPreferencesKey("launcher_hidden")
        val PARENT_PIN_HASH = stringPreferencesKey("parent_pin_hash")
        val PAIRED_DEVICES_JSON = stringPreferencesKey("paired_devices_json")
    }

    val pairedDevicesFlow: Flow<List<PairedDeviceRecord>> = context.kinDataStore.data.map { p ->
        val raw = p[Keys.PAIRED_DEVICES_JSON].orEmpty()
        if (raw.isBlank()) {
            emptyList()
        } else {
            runCatching { ProtocolJson.decodeFromString<List<PairedDeviceRecord>>(raw) }.getOrDefault(emptyList())
        }
    }

    val configFlow: Flow<PairingConfig> = context.kinDataStore.data.map { p ->
        PairingConfig(
            brokerWss = p[Keys.BROKER_WSS] ?: "",
            householdId = p[Keys.HOUSEHOLD_ID] ?: "",
            deviceName = p[Keys.DEVICE_NAME] ?: (Build.MODEL ?: "Android Device"),
            parentPubkey = p[Keys.PARENT_PUBKEY] ?: "",
            hotspotCertSha256 = p[Keys.HOTSPOT_SHA256] ?: "",
            hotspotPort = p[Keys.HOTSPOT_PORT] ?: 8443,
            localDirectHost = p[Keys.LOCAL_DIRECT_HOST] ?: "",
            enrolled = p[Keys.ENROLLED] ?: false,
            pendingEnrollmentToken = p[Keys.PENDING_ENROLL_TOKEN] ?: "",
            launcherHidden = p[Keys.LAUNCHER_HIDDEN] ?: false,
            parentPinHash = p[Keys.PARENT_PIN_HASH] ?: "",
        )
    }

    suspend fun getOrCreateIdentity(): DeviceIdentityKeyPair = cryptoInitMutex.withLock {
        val prefs = context.kinDataStore.data.first()
        val pub = prefs[Keys.PUB_KEY]
        val privEnc = prefs[Keys.PRIV_KEY_ENC]
        if (!pub.isNullOrBlank() && !privEnc.isNullOrBlank()) {
            val privB64 = KeystoreVault.decryptString(privEnc)
            return@withLock PairingCrypto.fromStoredKeys(pub, privB64)
        }
        val kp = PairingCrypto.generateEd25519KeyPair()
        val encryptedPriv = KeystoreVault.encryptString(kp.privateKeyBase64)
        context.kinDataStore.edit {
            it[Keys.PUB_KEY] = kp.publicKeyBase64
            it[Keys.PRIV_KEY_ENC] = encryptedPriv
        }
        kp
    }

    /** Parent-side 10-year self-signed ECDSA P-256 PKCS#12 keystore + SHA-256 fingerprint. */
    suspend fun getOrCreateHotspotTlsPkcs12(householdId: String): Pair<ByteArray, String> = cryptoInitMutex.withLock {
        val prefs = context.kinDataStore.data.first()
        val encP12 = prefs[Keys.HOTSPOT_P12_ENC]
        val sha = prefs[Keys.HOTSPOT_SHA256]
        if (!encP12.isNullOrBlank() && !sha.isNullOrBlank()) {
            return@withLock KeystoreVault.decrypt(encP12) to sha
        }
        val identity = PairingCrypto.generateHotspotTlsIdentity(householdId.ifBlank { "home" })
        val enc = KeystoreVault.encrypt(identity.pkcs12Bytes)
        context.kinDataStore.edit {
            it[Keys.HOTSPOT_P12_ENC] = enc
            it[Keys.HOTSPOT_SHA256] = identity.certSha256Hex
        }
        identity.pkcs12Bytes to identity.certSha256Hex
    }

    suspend fun getOrCreateHotspotEnrollSecret(): ByteArray = cryptoInitMutex.withLock {
        val prefs = context.kinDataStore.data.first()
        val enc = prefs[Keys.HOTSPOT_SECRET_ENC]
        if (!enc.isNullOrBlank()) {
            return@withLock KeystoreVault.decrypt(enc)
        }
        val secret = PairingCrypto.randomNonce(32)
        context.kinDataStore.edit {
            it[Keys.HOTSPOT_SECRET_ENC] = KeystoreVault.encrypt(secret)
        }
        secret
    }

    suspend fun applyQrPairing(qr: PairingQrPayload, deviceName: String? = null) {
        context.kinDataStore.edit {
            it[Keys.BROKER_WSS] = qr.brokerWss
            it[Keys.HOUSEHOLD_ID] = qr.householdId
            it[Keys.PARENT_PUBKEY] = qr.parentPubkey
            it[Keys.HOTSPOT_SHA256] = qr.hotspotCertSha256
            it[Keys.HOTSPOT_PORT] = qr.hotspotPort
            it[Keys.LOCAL_DIRECT_HOST] = qr.localHost.orEmpty()
            it[Keys.PENDING_ENROLL_TOKEN] = qr.enrollmentToken
            it[Keys.ENROLLED] = false
            if (!deviceName.isNullOrBlank()) {
                it[Keys.DEVICE_NAME] = deviceName
            }
        }
    }

    suspend fun saveParentBrokerConfig(brokerWss: String, householdId: String, enrollmentToken: String, deviceName: String) {
        context.kinDataStore.edit {
            it[Keys.BROKER_WSS] = brokerWss.trim()
            it[Keys.HOUSEHOLD_ID] = householdId.trim()
            it[Keys.DEVICE_NAME] = deviceName.trim().ifBlank { Build.MODEL ?: "Parent Phone" }
            if (enrollmentToken.isNotBlank()) {
                it[Keys.PENDING_ENROLL_TOKEN] = enrollmentToken.trim()
                it[Keys.ENROLLED] = false
            }
        }
    }

    suspend fun markEnrolled() {
        context.kinDataStore.edit {
            it[Keys.ENROLLED] = true
            it[Keys.PENDING_ENROLL_TOKEN] = ""
        }
    }

    suspend fun setLauncherHidden(hidden: Boolean) {
        context.kinDataStore.edit { it[Keys.LAUNCHER_HIDDEN] = hidden }
    }

    suspend fun setParentPin(pin: String) {
        val hash = hashPin(pin)
        context.kinDataStore.edit { it[Keys.PARENT_PIN_HASH] = hash }
    }

    suspend fun verifyParentPin(pin: String): Boolean {
        val saved = context.kinDataStore.data.first()[Keys.PARENT_PIN_HASH].orEmpty()
        if (saved.isBlank()) return false
        return MessageDigest.isEqual(saved.toByteArray(), hashPin(pin).toByteArray())
    }

    suspend fun loadPairedDevices(): List<PairedDeviceRecord> = pairedDevicesFlow.first()

    suspend fun upsertPairedDevice(record: PairedDeviceRecord) {
        context.kinDataStore.edit { prefs ->
            val current = prefs[Keys.PAIRED_DEVICES_JSON]?.takeIf { it.isNotBlank() }?.let {
                runCatching { ProtocolJson.decodeFromString<List<PairedDeviceRecord>>(it) }.getOrNull()
            }.orEmpty().associateBy { it.deviceId }.toMutableMap()
            val prev = current[record.deviceId]
            current[record.deviceId] = record.copy(
                pubkeyB64 = record.pubkeyB64.ifBlank { prev?.pubkeyB64.orEmpty() },
                deviceName = record.deviceName.ifBlank { prev?.deviceName ?: "Tablet ${record.deviceId.take(6)}" },
            )
            prefs[Keys.PAIRED_DEVICES_JSON] = ProtocolJson.encodeToString(current.values.toList())
        }
    }

    suspend fun renamePairedDevice(deviceId: String, newName: String) {
        val clean = newName.trim()
        if (clean.isBlank()) return
        context.kinDataStore.edit { prefs ->
            val current = prefs[Keys.PAIRED_DEVICES_JSON]?.takeIf { it.isNotBlank() }?.let {
                runCatching { ProtocolJson.decodeFromString<List<PairedDeviceRecord>>(it) }.getOrNull()
            }.orEmpty().map {
                if (it.deviceId == deviceId) it.copy(deviceName = clean) else it
            }
            prefs[Keys.PAIRED_DEVICES_JSON] = ProtocolJson.encodeToString(current)
        }
    }

    suspend fun removePairedDevice(deviceId: String) {
        context.kinDataStore.edit { prefs ->
            val current = prefs[Keys.PAIRED_DEVICES_JSON]?.takeIf { it.isNotBlank() }?.let {
                runCatching { ProtocolJson.decodeFromString<List<PairedDeviceRecord>>(it) }.getOrNull()
            }.orEmpty().filterNot { it.deviceId == deviceId }
            prefs[Keys.PAIRED_DEVICES_JSON] = ProtocolJson.encodeToString(current)
        }
    }

    private fun hashPin(pin: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("kc-pin:$pin".toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(digest)
    }

    companion object {
        private val cryptoInitMutex = Mutex()
    }
}
