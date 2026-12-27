package io.github.opentouchpad

import android.content.Context
import android.content.SharedPreferences

/**
 * Isolated app-private SharedPreferences wrapper for anonymous target-snap finishing habits.
 * Excluded from Android backup, device transfer, and JSON config export.
 */
internal class SnapHabitPrefs internal constructor(
    private val sp: SharedPreferences,
) {
    constructor(context: Context) : this(
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    fun load(): SnapHabitSnapshot {
        val version = sp.safeGetInt(KEY_VERSION, 0)
        if (version != SnapHabitSnapshot.SCHEMA_VERSION) {
            return SnapHabitSnapshot.EMPTY
        }
        return SnapHabitSnapshot(
            version = version,
            sampleCount = sp.safeGetFloat(KEY_SAMPLE_COUNT, 0f),
            speedHabit = sp.safeGetFloat(KEY_SPEED_HABIT, 0f),
            brakeHabit = sp.safeGetFloat(KEY_BRAKE_HABIT, 0f),
            lastUpdatedMs = sp.safeGetLong(KEY_LAST_UPDATED_MS, 0L),
        )
    }

    fun save(snapshot: SnapHabitSnapshot) {
        if (snapshot.isEmpty ||
            !snapshot.sampleCount.isFinite() ||
            !snapshot.speedHabit.isFinite() ||
            !snapshot.brakeHabit.isFinite()
        ) {
            clearIfNotEmpty()
            return
        }
        sp.edit()
            .putInt(KEY_VERSION, SnapHabitSnapshot.SCHEMA_VERSION)
            .putFloat(KEY_SAMPLE_COUNT, snapshot.sampleCount)
            .putFloat(KEY_SPEED_HABIT, snapshot.speedHabit.coerceIn(-1f, 1f))
            .putFloat(KEY_BRAKE_HABIT, snapshot.brakeHabit.coerceIn(-1f, 1f))
            .putLong(KEY_LAST_UPDATED_MS, snapshot.lastUpdatedMs.coerceAtLeast(0L))
            .apply()
    }

    fun clearIfNotEmpty() {
        val hasAny = sp.contains(KEY_VERSION) || runCatching { sp.all.isNotEmpty() }.getOrDefault(false)
        if (hasAny) {
            sp.edit().clear().apply()
        }
    }

    companion object {
        const val PREFS_NAME = "opentouchpad_snap_habits"
        const val PREFS_FILE = "opentouchpad_snap_habits.xml"
        internal const val KEY_VERSION = "v"
        internal const val KEY_SAMPLE_COUNT = "n"
        internal const val KEY_SPEED_HABIT = "s"
        internal const val KEY_BRAKE_HABIT = "d"
        internal const val KEY_LAST_UPDATED_MS = "t"

        fun clear(context: Context) {
            SnapHabitPrefs(context).clearIfNotEmpty()
        }
    }
}
