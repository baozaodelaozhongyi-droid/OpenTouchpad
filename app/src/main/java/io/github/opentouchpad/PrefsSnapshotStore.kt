package io.github.opentouchpad

import android.content.SharedPreferences
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory live slider preview override table shared across [Prefs] instances in the process.
 * Lets real-time sliders update overlay geometry/opacity without hitting disk on every drag frame.
 */
internal object LiveIntPreviewStore {
    private val overrides = ConcurrentHashMap<String, Int>()

    @Volatile
    private var hasOverrides = false

    fun get(sp: SharedPreferences, key: String, defaultValue: Int): Int {
        if (hasOverrides) {
            overrides[key]?.let { return it }
        }
        return sp.safeGetInt(key, defaultValue)
    }

    fun put(sp: SharedPreferences, key: String, value: Int) {
        clear(key)
        sp.edit().putInt(key, value).apply()
    }

    fun set(key: String, value: Int) {
        synchronized(overrides) {
            overrides[key] = value
            hasOverrides = true
        }
    }

    fun clear(key: String) {
        if (!hasOverrides) return
        synchronized(overrides) {
            overrides.remove(key)
            hasOverrides = overrides.isNotEmpty()
        }
    }

    fun clearAll() {
        if (!hasOverrides) return
        synchronized(overrides) {
            overrides.clear()
            hasOverrides = false
        }
    }
}

/**
 * Portable configuration snapshot export/import and full preference reset.
 */
internal class PrefsSnapshotStore(
    private val sp: SharedPreferences,
    private val clearPageCaches: () -> Unit,
) {
    /** Freeze values at the user's request. The worker sanitizes and encodes this snapshot once. */
    fun preparePortableExport(appVersion: String): () -> String {
        val snapshot = sp.all
        return { ConfigBackupCodec.encode(snapshot, appVersion) }
    }

    fun exportPortableSnapshot(): Map<String, Any> {
        val raw = sp.all
        return ConfigBackupCodec.sanitizeEntries(raw)
    }

    fun applyPortableSnapshot(
        entries: Map<String, Any>,
        allowEmptySnapshot: Boolean = false,
    ): Boolean {
        val sanitized = ConfigBackupCodec.sanitizeEntries(entries)
        if (sanitized.isEmpty() && (entries.isNotEmpty() || !allowEmptySnapshot)) {
            return false
        }

        LiveIntPreviewStore.clearAll()
        clearPageCaches()

        val editor = sp.edit()
        for (key in ConfigBackupCodec.PORTABLE_KEYS + sp.all.keys.filter(ConfigBackupCodec::isPortableKey)) {
            editor.remove(key)
        }
        // Clear legacy single-key button storage so imported layouts take precedence cleanly
        editor.remove("buttons")
        for ((key, value) in sanitized) {
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
            }
        }
        editor.apply()
        return true
    }

    fun resetAll() {
        LiveIntPreviewStore.clearAll()
        clearPageCaches()
        PrefsMigration.markAllCompleted(sp.edit().clear()).apply()
    }
}
