package com.vantagecontrol.app

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject

enum class TlsMode { AUTO, ON, OFF }

data class SavedSettings(
    val host: String,
    val username: String,
    val password: String,
    val tlsMode: TlsMode = TlsMode.AUTO,
    /** RemoteVantage only: the address used away from home (e.g. a public IP). Empty = home only. */
    val remoteHost: String = "",
    /** RemoteVantage only: the Equinox Mobile Passcode, for control through the Equinox port (41101). */
    val equinoxPasscode: String = "",
) {
    /** The Equinox port is a fallback for RemoteVantage, where the router may forward only that port. */
    val equinoxEnabled: Boolean get() = BuildConfig.REMOTE
    /** The controller's identity for the device cache: the home address, else the remote one. */
    val cacheKey: String get() = host.ifEmpty { remoteHost }
    override fun toString() = "SavedSettings(host=$host, remoteHost=$remoteHost, user=$username, tls=$tlsMode)"
}

/**
 * Credentials live in EncryptedSharedPreferences. That can fail (Keystore key lost after a
 * restore or device transfer, OEM Keystore bugs). Instead of crashing at launch, the store wipes
 * the unreadable file and starts again, and as a last resort keeps settings in memory only.
 * The device list cache holds no secrets, so it uses plain preferences.
 */
class SettingsStore(private val ctx: Context) {
    private val secure: SharedPreferences? = openSecure()
    private val cache: SharedPreferences = ctx.getSharedPreferences("vantage_cache", Context.MODE_PRIVATE)
    private var memory: SavedSettings? = null

    /** True when unreadable saved settings were wiped at startup, so the user can be told why they're gone. */
    var wasReset = false
        private set

    /** False when settings can't be saved across restarts. */
    val persistent: Boolean get() = secure != null

    private fun create(): SharedPreferences {
        val key = MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        return EncryptedSharedPreferences.create(
            ctx, FILE, key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    private fun tryOpen(): SharedPreferences = create().also { it.all } // force a decrypt now, so corruption shows up here

    private fun openSecure(): SharedPreferences? = try {
        tryOpen()
    } catch (e: Exception) {
        Log.w(TAG, "Secure prefs unreadable, retrying once", e)
        try {
            tryOpen() // the Keystore sometimes fails transiently right after boot
        } catch (e1: Exception) {
            Log.w(TAG, "Secure prefs still unreadable, resetting", e1)
            wasReset = true
            runCatching { ctx.deleteSharedPreferences(FILE) }
            // The master key itself may be the broken part (e.g. after a restore); recreate it too.
            runCatching {
                java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                    .deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
            }
            try { create() } catch (e2: Exception) {
                Log.e(TAG, "Secure prefs unavailable; settings kept in memory only", e2)
                null
            }
        }
    }

    fun load(): SavedSettings? {
        val p = secure ?: return memory
        return try {
            val host = p.getString("host", "") ?: ""
            val remote = p.getString("remoteHost", "") ?: ""
            if (host.isBlank() && remote.isBlank()) return null
            val mode = when {
                p.contains("tlsMode") -> runCatching { TlsMode.valueOf(p.getString("tlsMode", "AUTO")!!) }.getOrDefault(TlsMode.AUTO)
                p.contains("tls") -> if (p.getBoolean("tls", true)) TlsMode.ON else TlsMode.OFF // v1.0.x settings
                else -> TlsMode.AUTO
            }
            SavedSettings(host, p.getString("user", "") ?: "", p.getString("pass", "") ?: "", mode, remote,
                p.getString("eqPass", "") ?: "")
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't read settings", e)
            null
        }
    }

    fun save(s: SavedSettings) {
        memory = s
        val p = secure ?: return
        runCatching {
            p.edit().clear().putString("host", s.host).putString("user", s.username)
                .putString("pass", s.password).putString("tlsMode", s.tlsMode.name)
                .putString("remoteHost", s.remoteHost).putString("eqPass", s.equinoxPasscode).apply()
        }.onFailure { Log.w(TAG, "Couldn't save settings", it) }
    }

    /** True once TLS has worked for [host]; AUTO mode then stays on TLS. Kept per address (home and remote). */
    fun tlsConfirmed(host: String) =
        cache.getString("tlsHost", null) == host || host in (cache.getStringSet("tlsHosts", null) ?: emptySet())

    fun setTlsConfirmed(host: String) {
        val set = (cache.getStringSet("tlsHosts", null) ?: emptySet()) + host
        cache.edit().putStringSet("tlsHosts", set).apply()
    }

    /**
     * This phone's serial number on the Equinox bus, made up once and kept: the controller licenses
     * Equinox devices by serial, so a new one each time would use up a license per session.
     */
    fun equinoxSerial(): Int {
        cache.getInt("eqSerial", 0).takeIf { it > 0 }?.let { return it }
        val n = java.security.SecureRandom().nextInt(0x7fffffff - 1_000_000) + 1_000_000
        cache.edit().putInt("eqSerial", n).apply()
        return n
    }

    /** The remote address where the Equinox port worked last time, so it's tried first. */
    fun equinoxHost(): String? = cache.getString("eqHost", null)
    fun setEquinoxHost(host: String) { cache.edit().putString("eqHost", host).apply() }

    /** Remembered controller certificates (trust on first use). No secrets: fingerprints are public. */
    val pins: CertPins = object : CertPins {
        override fun get(key: String) = cache.getString("pin:$key", null)
        override fun put(key: String, fingerprint: String) { cache.edit().putString("pin:$key", fingerprint).apply() }
    }

    fun hasPins() = cache.all.keys.any { it.startsWith("pin:") }

    /** Forgets remembered certificates and which addresses use TLS (controller replaced or moved). */
    fun forgetCertificates() {
        val e = cache.edit()
        cache.all.keys.filter { it.startsWith("pin:") }.forEach { e.remove(it) }
        e.remove("tlsHost").remove("tlsHosts").apply()
    }

    /** Last device list fetched from [host], so the app has something to show when offline. */
    fun loadDevices(host: String): Map<Int, Device> = try {
        val root = JSONObject(cache.getString("devices", null) ?: "{}")
        if (root.optString("host") != host) emptyMap() else {
            val arr = root.optJSONArray("items") ?: JSONArray()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val kind = runCatching { Kind.valueOf(o.getString("kind")) }.getOrNull() ?: return@mapNotNull null
                Device(
                    vid = o.getInt("vid"), name = o.optString("name"), area = o.optString("area", "Other"),
                    kind = kind, type = o.optString("type"), isRelay = o.optBoolean("relay"),
                )
            }.associateBy { it.vid }
        }
    } catch (e: Exception) {
        Log.w(TAG, "Device cache unreadable", e)
        emptyMap()
    }

    fun saveDevices(host: String, devices: Collection<Device>) {
        runCatching {
            val arr = JSONArray()
            devices.forEach {
                arr.put(JSONObject().put("vid", it.vid).put("name", it.name).put("area", it.area)
                    .put("kind", it.kind.name).put("type", it.type).put("relay", it.isRelay))
            }
            cache.edit().putString("devices", JSONObject().put("host", host).put("items", arr).toString()).apply()
        }
    }

    private companion object {
        const val FILE = "vantage_secure"
        const val TAG = "SettingsStore"
    }
}
