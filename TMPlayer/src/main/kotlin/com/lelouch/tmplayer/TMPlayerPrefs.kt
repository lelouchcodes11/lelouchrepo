package com.lelouch.tmplayer

import android.content.Context
import android.content.SharedPreferences
import com.fasterxml.jackson.databind.ObjectMapper
import com.lelouch.tmplayer.mtproto.DcAuthState
import com.lelouch.tmplayer.mtproto.MtCrypto
import com.lelouch.tmplayer.mtproto.PeerKind
import com.lelouch.tmplayer.mtproto.TelegramChat
import com.lelouch.tmplayer.mtproto.TelegramSessionStore

/**
 * Persistent storage backed by the extension-owned SharedPreferences file `tmplayer_prefs`.
 *
 * Using an extension-owned file name ensures compatibility with BOTH:
 * - Android CloudStream (standard app-private SharedPreferences), and
 * - CloudStream Desktop (CS3D), which syncs extension-owned `.xml` preference files
 *   in full from the Settings UI into the Windows AppContainer sandbox on dialog close.
 */
internal class TMPlayerPrefs(context: Context) : TelegramSessionStore {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun loadHomeDc(): Int = prefs.getInt(KEY_HOME_DC, 2).coerceIn(1, 5)

    override fun saveHomeDc(dcId: Int) {
        prefs.edit().putInt(KEY_HOME_DC, dcId.coerceIn(1, 5)).apply()
    }

    override fun loadDcAuth(dcId: Int): DcAuthState? {
        val b64 = prefs.getString("${KEY_DC_KEY_PREFIX}$dcId", null) ?: return null
        val key = runCatching { MtCrypto.base64Decode(b64) }.getOrNull() ?: return null
        if (key.size != 256) return null
        val salt = prefs.getLong("${KEY_DC_SALT_PREFIX}$dcId", 0L)
        val authorized = prefs.getBoolean("${KEY_DC_AUTH_PREFIX}$dcId", false)
        return DcAuthState(dcId, key, salt, authorized)
    }

    override fun saveDcAuth(state: DcAuthState) {
        prefs.edit()
            .putString("${KEY_DC_KEY_PREFIX}${state.dcId}", MtCrypto.base64Encode(state.authKey))
            .putLong("${KEY_DC_SALT_PREFIX}${state.dcId}", state.serverSalt)
            .putBoolean("${KEY_DC_AUTH_PREFIX}${state.dcId}", state.authorized)
            .apply()
    }

    override fun clearAllAuth() {
        val editor = prefs.edit()
        for (dc in 1..5) {
            editor.remove("${KEY_DC_KEY_PREFIX}$dc")
            editor.remove("${KEY_DC_SALT_PREFIX}$dc")
            editor.remove("${KEY_DC_AUTH_PREFIX}$dc")
        }
        editor.remove(KEY_HOME_DC)
        editor.remove(KEY_USER_SUMMARY)
        editor.remove(KEY_SELECTED_CHATS)
        editor.apply()
    }

    private fun decodeObfHex(hex: String, seed: Int): String {
        val clean = hex.trim()
        if (clean.length < 32 || clean.length % 2 != 0) return ""
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val byteVal = clean.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return ""
            out[i] = (byteVal xor ((seed + i * 17) and 0xff)).toByte()
        }
        return String(out, Charsets.UTF_8).trim()
    }

    private fun bakedApiId(): Int {
        val obf = BuildConfig.TG_API_ID_OBF
        return if (obf != 0) (obf xor 0x3C5A791B) else 0
    }

    private fun bakedApiHash(): String = decodeObfHex(BuildConfig.TG_API_HASH_OBF, 0x5A)

    private fun bakedTmdbKey(): String = decodeObfHex(BuildConfig.TMDB_API_KEY_OBF, 0x6D)

    fun hasBakedCredentials(): Boolean =
        bakedApiId() > 0 && bakedApiHash().length >= 16

    fun tmdbApiKey(): String {
        val override = prefs.getString(KEY_OVERRIDE_TMDB_KEY, "").orEmpty().trim()
        if (override.length >= 16) return override
        return bakedTmdbKey()
    }

    fun isTmdbEnabled(): Boolean = prefs.getBoolean(KEY_TMDB_ENABLED, true)

    fun setTmdbEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_TMDB_ENABLED, enabled).apply()
    }

    override fun apiId(): Int {
        val baked = bakedApiId()
        if (baked > 0) return baked
        return prefs.getInt(KEY_OVERRIDE_API_ID, 0)
    }

    override fun apiHash(): String {
        val baked = bakedApiHash()
        if (baked.length >= 16) return baked
        return prefs.getString(KEY_OVERRIDE_API_HASH, "").orEmpty().trim()
    }

    fun saveApiOverride(apiId: Int, apiHash: String) {
        prefs.edit()
            .putInt(KEY_OVERRIDE_API_ID, apiId)
            .putString(KEY_OVERRIDE_API_HASH, apiHash.trim())
            .apply()
    }

    override fun loadUserSummary(): String? = prefs.getString(KEY_USER_SUMMARY, null)

    override fun saveUserSummary(summary: String?) {
        val ed = prefs.edit()
        if (summary.isNullOrBlank()) ed.remove(KEY_USER_SUMMARY) else ed.putString(KEY_USER_SUMMARY, summary)
        ed.apply()
    }

    fun loadSelectedChats(): List<TelegramChat> {
        val raw = prefs.getString(KEY_SELECTED_CHATS, null) ?: return emptyList()
        return deserializeChats(raw)
    }

    fun saveSelectedChats(chats: List<TelegramChat>) {
        prefs.edit().putString(KEY_SELECTED_CHATS, serializeChats(chats)).apply()
    }

    /** Changes whenever login state or DC auth changes so the provider can recreate its live client cleanly. */
    fun authFingerprint(): String {
        val dc = loadHomeDc()
        val key = prefs.getString("${KEY_DC_KEY_PREFIX}$dc", "").orEmpty().take(16)
        val auth = prefs.getBoolean("${KEY_DC_AUTH_PREFIX}$dc", false)
        return "$dc:$auth:$key:${apiId()}"
    }

    companion object {
        const val PREFS_NAME = "tmplayer_prefs"
        private const val KEY_HOME_DC = "home_dc"
        private const val KEY_DC_KEY_PREFIX = "dc_key_"
        private const val KEY_DC_SALT_PREFIX = "dc_salt_"
        private const val KEY_DC_AUTH_PREFIX = "dc_auth_"
        private const val KEY_USER_SUMMARY = "user_summary"
        private const val KEY_SELECTED_CHATS = "selected_chats_json"
        private const val KEY_OVERRIDE_API_ID = "override_api_id"
        private const val KEY_OVERRIDE_API_HASH = "override_api_hash"
        private const val KEY_TMDB_ENABLED = "tmdb_enabled"
        private const val KEY_OVERRIDE_TMDB_KEY = "override_tmdb_key"

        private val jsonMapper = ObjectMapper()

        internal fun serializeChats(chats: List<TelegramChat>): String {
            val arr = jsonMapper.createArrayNode()
            for (c in chats) {
                val obj = jsonMapper.createObjectNode()
                obj.put("kind", c.kind.code)
                obj.put("id", c.id)
                obj.put("accessHash", c.accessHash)
                obj.put("title", c.title)
                if (c.username != null) obj.put("username", c.username)
                obj.put("typeLabel", c.typeLabel)
                arr.add(obj)
            }
            return jsonMapper.writeValueAsString(arr)
        }

        internal fun deserializeChats(raw: String): List<TelegramChat> {
            val tree = runCatching { jsonMapper.readTree(raw) }.getOrNull() ?: return emptyList()
            if (!tree.isArray) return emptyList()
            val out = ArrayList<TelegramChat>(tree.size())
            for (node in tree) {
                val kind = PeerKind.fromCode(node.path("kind").asText("channel"))
                val id = node.path("id").asLong(0L)
                val accessHash = node.path("accessHash").asLong(0L)
                val title = node.path("title").asText("").trim()
                if (title.isEmpty()) continue
                val username = node.get("username")?.takeIf { !it.isNull }?.asText()
                val typeLabel = node.path("typeLabel").asText("")
                out.add(TelegramChat(kind, id, accessHash, title, username, typeLabel))
            }
            return out
        }
    }
}
