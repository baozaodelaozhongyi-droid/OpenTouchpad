package io.github.opentouchpad

import android.content.SharedPreferences

/**
 * Android-faithful in-memory SharedPreferences double for pure-JVM unit tests:
 * - Throws [ClassCastException] on typed getter mismatch (matching Android SharedPreferencesImpl).
 * - Dispatches [SharedPreferences.OnSharedPreferenceChangeListener] notifications after commit/apply.
 */
internal class StrictFakeSharedPreferences(
    initial: Map<String, Any> = emptyMap(),
) : SharedPreferences {
    private val map = LinkedHashMap<String, Any>(initial)
    private val listeners = LinkedHashSet<SharedPreferences.OnSharedPreferenceChangeListener>()

    override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)

    override fun getString(key: String, defValue: String?): String? {
        if (!map.containsKey(key)) return defValue
        return map[key] as String
    }

    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? {
        if (!map.containsKey(key)) return defValues
        @Suppress("UNCHECKED_CAST")
        return map[key] as MutableSet<String>
    }

    override fun getInt(key: String, defValue: Int): Int {
        if (!map.containsKey(key)) return defValue
        return map[key] as Int
    }

    override fun getLong(key: String, defValue: Long): Long {
        if (!map.containsKey(key)) return defValue
        return map[key] as Long
    }

    override fun getFloat(key: String, defValue: Float): Float {
        if (!map.containsKey(key)) return defValue
        return map[key] as Float
    }

    override fun getBoolean(key: String, defValue: Boolean): Boolean {
        if (!map.containsKey(key)) return defValue
        return map[key] as Boolean
    }

    override fun contains(key: String): Boolean = map.containsKey(key)

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private var clearRequested = false
        private val removals = mutableSetOf<String>()
        private val puts = LinkedHashMap<String, Any?>()

        override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { puts[key] = value }
        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = apply { puts[key] = values }
        override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { puts[key] = value }
        override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { puts[key] = value }
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { puts[key] = value }
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { puts[key] = value }

        override fun remove(key: String): SharedPreferences.Editor = apply {
            removals.add(key)
            puts.remove(key)
        }

        override fun clear(): SharedPreferences.Editor = apply {
            clearRequested = true
            removals.clear()
            puts.clear()
        }

        override fun commit(): Boolean {
            apply()
            return true
        }

        override fun apply() {
            val changedKeys = LinkedHashSet<String>()
            if (clearRequested) {
                changedKeys.addAll(map.keys)
                map.clear()
            }
            for (k in removals) {
                if (map.remove(k) != null) changedKeys.add(k)
            }
            for ((k, v) in puts) {
                if (v == null) {
                    if (map.remove(k) != null) changedKeys.add(k)
                } else {
                    val prev = map.put(k, v)
                    if (prev != v) changedKeys.add(k)
                }
            }
            val snapshotListeners = listeners.toList()
            for (k in changedKeys) {
                for (listener in snapshotListeners) {
                    listener.onSharedPreferenceChanged(this@StrictFakeSharedPreferences, k)
                }
            }
        }
    }

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) {
        if (listener != null) listeners.add(listener)
    }

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) {
        if (listener != null) listeners.remove(listener)
    }

    fun rawPut(key: String, value: Any) {
        map[key] = value
    }

    fun snapshot(): Map<String, Any> = LinkedHashMap(map)
}
