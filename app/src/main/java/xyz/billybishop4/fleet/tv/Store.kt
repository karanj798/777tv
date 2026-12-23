package xyz.billybishop4.fleet.tv

import android.content.Context
import android.os.Build
import android.security.KeyPairGeneratorSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.util.Date
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.security.auth.x500.X500Principal
import org.json.JSONArray
import org.json.JSONObject

class Store(context: Context) : ActiveAccountStore {
    private val appContext = context.applicationContext
    private val prefs = context.getSharedPreferences("fleet-tv", Context.MODE_PRIVATE)
    private val filesDir = context.filesDir
    private var progressSource:String?=null
    private var progressEntries:List<Progress> = emptyList()
    var readWarning: String? = null; private set
    private fun array(key: String): JSONArray = try { JSONArray(prefs.getString(key, "[]")) }
        catch (_: Exception) { readWarning = "Some saved titles or history could not be read. You can clear them in Settings."; JSONArray() }
    fun preferences(): Preferences = runCatching { Preferences.decode(JSONObject(prefs.getString("preferences", "{}")!!)) }.getOrElse { Preferences() }
    fun preferences(value: Preferences) { prefs.edit().putString("preferences", value.json().toString()).apply() }
    /**
     * The legacy default-profile designation, read from the raw stored
     * preferences JSON: [Preferences] no longer carries the field (a
     * stored "defaultProfileId" key is orphaned and never decoded), but
     * the one-time active-account seeding still needs the value the
     * previous build stored. Blank when none was ever set.
     */
    fun legacyDefaultProfileId(): String = runCatching { JSONObject(prefs.getString("preferences", "{}")!!).optString("defaultProfileId").take(256) }.getOrDefault("")
    /** The app's current profile: the last explicitly opened or currently serving provider, persisted so a restart resumes on it. Managed state, not a user preference — there is no default-profile designation anymore. */
    fun currentProfileId(): String = prefs.getString("current-profile-id", "")!!
    fun currentProfileId(value: String) { prefs.edit().putString("current-profile-id", value).apply() }
    /** One-shot marker for the upgrade seeding of active accounts from the legacy default (see StalkerAccounts.seedActiveFromLegacyDefault): set only once the seed has actually run. */
    fun activeStateSeeded(): Boolean = prefs.getBoolean("active-state-seeded-v1", false)
    fun markActiveStateSeeded() { prefs.edit().putBoolean("active-state-seeded-v1", true).apply() }
    fun favorites(): Set<String> = prefs.getStringSet("channel-favorites", emptySet())!!.toSet()
    fun favorites(value: Set<String>) { prefs.edit().putStringSet("channel-favorites", value.toSet()).apply() }
    fun hiddenCategories() = readHiddenCategories("hidden-channel-categories")
    fun hiddenCategories(value: Map<String, Set<String>>) = writeHiddenCategories("hidden-channel-categories", value)
    fun hiddenVodCategories() = readHiddenCategories("hidden-vod-categories")
    fun hiddenVodCategories(value: Map<String, Set<String>>) = writeHiddenCategories("hidden-vod-categories", value)
    /** Group-scoped VOD hidden categories: hostname group key → normalized category titles. The legacy [hiddenVodCategories] above stays per-profile and id-valued, read only by the one-time lazy migration. */
    fun hiddenVodGroupCategories() = readHiddenCategories("hidden-vod-categories-by-group")
    fun hiddenVodGroupCategories(value: Map<String, Set<String>>) = writeHiddenCategories("hidden-vod-categories-by-group", value)
    private fun readHiddenCategories(key: String): Map<String, Set<String>> = runCatching {
        val data = JSONObject(prefs.getString(key, "{}")!!)
        data.keys().asSequence().mapNotNull { id -> data.optJSONArray(id)?.let { groups ->
            id to (0 until groups.length()).mapNotNull { groups.opt(it) as? String }.toSet()
        } }.toMap()
    }.getOrDefault(emptyMap())
    private fun writeHiddenCategories(key: String, value: Map<String, Set<String>>) {
        val data = JSONObject()
        value.forEach { (id, groups) -> if (groups.isNotEmpty()) data.put(id, JSONArray(groups.sorted())) }
        prefs.edit().putString(key, data.toString()).apply()
    }
    override fun activeByHost(): Map<String, String> = runCatching {
        val data = JSONObject(prefs.getString("active-provider-by-host", "{}")!!)
        data.keys().asSequence().mapNotNull { host -> (data.opt(host) as? String)?.let { host to it } }.toMap()
    }.getOrDefault(emptyMap())
    override fun setActiveByHost(value: Map<String, String>) {
        val data = JSONObject()
        value.forEach { (host, id) -> data.put(host, id) }
        prefs.edit().putString("active-provider-by-host", data.toString()).apply()
    }
    override fun usage(): Map<String, AccountUsage> = runCatching {
        val data = JSONObject(prefs.getString("account-usage", "{}")!!)
        data.keys().asSequence().mapNotNull { id -> data.optJSONObject(id)?.let { id to AccountUsage(it.optLong("count", 0), it.optLong("lastUsed", 0), it.optLong("lastFailed", 0)) } }.toMap()
    }.getOrDefault(emptyMap())
    override fun setUsage(value: Map<String, AccountUsage>) {
        val data = JSONObject()
        value.forEach { (id, usage) -> data.put(id, JSONObject().put("count", usage.count).put("lastUsed", usage.lastUsedMs).put("lastFailed", usage.lastFailureMs)) }
        prefs.edit().putString("account-usage", data.toString()).apply()
    }
    fun clearHistory() { prefs.edit().remove("progress").apply();progressSource=null;progressEntries=emptyList(); readWarning = null }
    fun saved(): List<Title> = Decode.titles(array("saved"))
    fun saveTitles(titles: List<Title>) { prefs.edit().putString("saved", JSONArray(titles.take(500).map { it.json() }).toString()).apply() }
    /** Local VOD favorites (snapshots, per provider), stored like [saved]: a JSON array whose entries decode one by one, skipping malformed rows. */
    fun vodFavorites(): List<VodFavorite> = array("vod-favorites").objects().mapNotNull { VodFavorite.decode(it) }
    fun vodFavorites(value: List<VodFavorite>) { prefs.edit().putString("vod-favorites", JSONArray(value.take(500).map { it.json() }).toString()).apply() }
    fun progress(): List<Progress> {
        val raw=prefs.getString("progress","[]")!!
        if(raw==progressSource)return progressEntries
        val data=try { JSONArray(raw) } catch(_:Exception) { readWarning="Some saved titles or history could not be read. You can clear them in Settings.";JSONArray() }
        val entries=data.objects().mapNotNull { j ->
        runCatching {
            val ep = j.optJSONObject("episode")?.let { Episode(it.getString("id"), it.getInt("season"), it.getInt("number"), it.getString("name"),(it.opt("description") as? String).orEmpty()) }
            Progress(Decode.title(j.getJSONObject("title")), ep, j.getLong("position"), j.getLong("duration"), j.getLong("updated"))
        }.getOrNull()
        }
        progressSource=raw;progressEntries=entries
        return entries
    }
    fun progress(p: Progress) {
        val entries = (listOf(p) + progress().filter { it.key != p.key }).take(100).map {
            // History never retains a series' full episode catalog; its disk
            // format also omits episodes. Cache exactly that lightweight form.
            if(it.positionMs<0 || it.durationMs<0 || it.title.episodes.isNotEmpty())
                it.copy(title=it.title.copy(episodes=emptyList()),positionMs=it.positionMs.coerceAtLeast(0),durationMs=it.durationMs.coerceAtLeast(0)) else it
        }
        val raw=JSONArray(entries.map {
            JSONObject().put("title", it.title.json()).put("position", it.positionMs.coerceAtLeast(0)).put("duration", it.durationMs.coerceAtLeast(0)).put("updated", it.updated)
                .put("episode", it.episode?.let { e -> JSONObject().put("id", e.id).put("season", e.season).put("number", e.number).put("name", e.name).put("description",e.description) })
        }).toString()
        prefs.edit().putString("progress",raw).apply();progressSource=raw;progressEntries=entries
    }
    private val legacyKeys = HashMap<String, SecretKey>()
    private fun key(alias:String="fleet-tv-providers"): SecretKey {
        // AndroidKeyStore symmetric keys (KeyGenParameterSpec) are API 23+.
        // On API 22 (Fire OS 5) an RSA keypair in the keystore wraps a
        // random AES-256 key instead; the encrypted blob format above
        // this layer is identical either way.
        if (Build.VERSION.SDK_INT < 23) return legacyKey(alias)
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return (ks.getKey(alias, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    @Suppress("DEPRECATION")
    @Synchronized
    private fun legacyKey(alias: String): SecretKey = legacyKeys.getOrPut(alias) {
        val rsaAlias = "$alias-rsa"
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        var entry = ks.getEntry(rsaAlias, null) as? KeyStore.PrivateKeyEntry
        if (entry == null) {
            val start = Date()
            val end = Date(start.time + 25L * 365 * 24 * 60 * 60 * 1000)
            KeyPairGenerator.getInstance("RSA", "AndroidKeyStore").apply {
                initialize(KeyPairGeneratorSpec.Builder(appContext)
                    .setAlias(rsaAlias)
                    .setSubject(X500Principal("CN=$rsaAlias"))
                    .setSerialNumber(BigInteger.ONE)
                    .setKeySize(2048)
                    .setStartDate(start).setEndDate(end)
                    .build())
            }.generateKeyPair()
            entry = ks.getEntry(rsaAlias, null) as KeyStore.PrivateKeyEntry
        }
        val wrappedPref = "wrapped-key-$alias"
        val wrapped = prefs.getString(wrappedPref, null)
        val raw = if (wrapped != null) {
            unwrapAesKey(entry.privateKey, Base64.decode(wrapped, Base64.NO_WRAP))
        } else {
            val generated = ByteArray(32).also { SecureRandom().nextBytes(it) }
            prefs.edit().putString(wrappedPref,
                Base64.encodeToString(wrapAesKey(entry.certificate.publicKey, generated), Base64.NO_WRAP)).apply()
            generated
        }
        require(raw.size == 32) { "wrapped key has unexpected length" }
        SecretKeySpec(raw, "AES")
    }
    @Synchronized
    private fun deleteKey(alias: String) {
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null); deleteEntry(alias); deleteEntry("$alias-rsa")
        }
        legacyKeys.remove(alias)
        prefs.edit().remove("wrapped-key-$alias").apply()
    }
    fun providers(): Result<List<Provider>> = runCatching {
        val blob = prefs.getString("providers-encrypted", null) ?: return@runCatching emptyList()
        val parts = blob.split(':', limit = 2)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
        JSONArray(String(c.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)).objects().map {
            Provider(it.getString("id"), it.getString("name"), it.getString("url"), it.getString("kind"), it.optString("username"), it.optString("password"),
                it.optString("userAgent"), it.optString("mac"), it.optString("serialNumber"), it.optString("deviceId"), it.optString("deviceId2"), it.optString("signature"),
                it.optString("stbType", "MAG250"), it.optString("timezone"), it.optString("hwVersion"), it.optString("hwVersion2"), it.optString("pin"), it.optString("version"), it.optString("imageVersion"))
        }
    }
    fun providers(providers: List<Provider>) {
        val raw = JSONArray(providers.map { JSONObject().put("id", it.id).put("name", it.name).put("url", it.url).put("kind", it.kind).put("username", it.username).put("password", it.password)
            .put("userAgent", it.userAgent).put("mac", it.mac).put("serialNumber", it.serialNumber).put("deviceId", it.deviceId).put("deviceId2", it.deviceId2)
            .put("signature", it.signature).put("stbType", it.stbType).put("timezone", it.timezone).put("hwVersion", it.hwVersion)
            .put("hwVersion2", it.hwVersion2).put("pin", it.pin).put("version", it.version).put("imageVersion", it.imageVersion) }).toString()
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, key())
        val blob = Base64.encodeToString(c.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(c.doFinal(raw.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        prefs.edit().putString("providers-encrypted", blob).apply()
    }
    fun resetProviders() {
        deleteKey("fleet-tv-providers")
        prefs.edit().remove("providers-encrypted").remove("hidden-channel-categories").remove("hidden-vod-categories").remove("hidden-vod-categories-by-group").remove("active-provider-by-host").remove("account-usage").remove("current-profile-id").apply()
        stalkerCatalogCache().clearAll()
    }
    /** Catalog cache rooted in app-private internal storage, never in SharedPreferences. */
    fun stalkerCatalogCache(): StalkerCatalogFileCache = StalkerCatalogFileCache(java.io.File(filesDir, "stalker-catalog"))
    fun deleteStalkerCatalog(provider: Provider) { stalkerCatalogCache().delete(provider) }
    fun addons():Result<List<Addon>> = runCatching {
        val blob=prefs.getString("addons-encrypted",null)?:return@runCatching defaultAddons()
        val parts=blob.split(':',limit=2);require(parts.size==2)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key("fleet-tv-addons"),GCMParameterSpec(128,Base64.decode(parts[0],Base64.NO_WRAP)))
        cipher.updateAAD("fleet-tv-addons:v1".toByteArray(Charsets.UTF_8))
        val data=JSONArray(String(cipher.doFinal(Base64.decode(parts[1],Base64.NO_WRAP)),Charsets.UTF_8))
        (0 until data.length()).map { Addon.fromJson(data.getJSONObject(it)) }
    }
    fun addons(value:List<Addon>) {
        val raw=JSONArray(value.map{it.json()}).toString().toByteArray(Charsets.UTF_8)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,key("fleet-tv-addons"))
        cipher.updateAAD("fleet-tv-addons:v1".toByteArray(Charsets.UTF_8))
        val blob=Base64.encodeToString(cipher.iv,Base64.NO_WRAP)+":"+Base64.encodeToString(cipher.doFinal(raw),Base64.NO_WRAP)
        prefs.edit().putString("addons-encrypted",blob).apply()
    }
    fun resetAddons() {
        deleteKey("fleet-tv-addons")
        prefs.edit().remove("addons-encrypted").apply()
    }
}

/** RSA-wraps a raw AES key for storage (pre-API 23 keystore pattern). */
internal fun wrapAesKey(publicKey: PublicKey, rawKey: ByteArray): ByteArray =
    Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.ENCRYPT_MODE, publicKey) }
        .doFinal(rawKey)

/** Unwraps a raw AES key wrapped by [wrapAesKey]. */
internal fun unwrapAesKey(privateKey: PrivateKey, wrapped: ByteArray): ByteArray =
    Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.DECRYPT_MODE, privateKey) }
        .doFinal(wrapped)
