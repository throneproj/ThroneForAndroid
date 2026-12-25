package io.nekohasekai.sagernet.database.preference

import android.os.Bundle
import androidx.core.os.BundleCompat
import androidx.preference.PreferenceDataStore
import io.nekohasekai.sagernet.Key
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/** The rows of the open editor, kept in memory only. A value of another type reads as missing. */
class MemoryPreferenceStore : PreferenceDataStore() {

    private val values = ConcurrentHashMap<String, Any>()
    private val listeners = CopyOnWriteArraySet<OnPreferenceDataStoreChangeListener>()

    private companion object {
        const val STATE_ROWS = "editorRows"
        const val MAX_STATE_CHARS = 128 * 1024
    }

    operator fun contains(key: String) = values.containsKey(key)

    /** The rows live in this process only; an editor's saved state carries them into the next one. */
    fun saveTo(state: Bundle) {
        val rows = HashMap(values)
        if (rows.values.sumOf { it.toString().length } <= MAX_STATE_CHARS) state.putSerializable(STATE_ROWS, rows)
    }

    /**
     * False when the editor has to load its rows. A row the JSON editor above it stored meanwhile stays, as an unsaved
     * change; only the text in [draft] is none before the editor takes it over.
     */
    fun restoreFrom(state: Bundle?, draft: String? = null): Boolean {
        if (state == null) {
            values.clear()
            return false
        }
        val loaded = Key.PROFILE_DIRTY in this
        val rows = BundleCompat.getSerializable(state, STATE_ROWS, HashMap::class.java) ?: return loaded
        for ((key, value) in rows) {
            val present = if (loaded) values[key as String] else values.putIfAbsent(key as String, value as Any)
            if (present != null && present != value && key != draft) values[Key.PROFILE_DIRTY] = true
        }
        return true
    }

    fun getString(key: String) = values[key] as? String
    fun getStringSet(key: String) = getStringSet(key, null)

    override fun getBoolean(key: String, defValue: Boolean) = values[key] as? Boolean ?: defValue
    override fun getInt(key: String, defValue: Int) = getLong(key, defValue.toLong()).toInt()
    override fun getLong(key: String, defValue: Long) = values[key] as? Long ?: defValue
    override fun getString(key: String, defValue: String?) = getString(key) ?: defValue

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: MutableSet<String>?) =
        (values[key] as? Set<String>)?.toMutableSet() ?: defValues

    override fun putBoolean(key: String, value: Boolean) = put(key, value)
    override fun putInt(key: String, value: Int) = put(key, value.toLong())
    override fun putLong(key: String, value: Long) = put(key, value)
    override fun putString(key: String, value: String?) = put(key, value)
    override fun putStringSet(key: String, values: MutableSet<String>?) = put(key, values?.toSet())

    private fun put(key: String, value: Any?) {
        if (value == null) values.remove(key) else values[key] = value
        listeners.forEach { it.onPreferenceDataStoreChanged(this, key) }
    }

    fun registerChangeListener(listener: OnPreferenceDataStoreChangeListener) {
        listeners.add(listener)
    }

    fun unregisterChangeListener(listener: OnPreferenceDataStoreChangeListener) {
        listeners.remove(listener)
    }
}
