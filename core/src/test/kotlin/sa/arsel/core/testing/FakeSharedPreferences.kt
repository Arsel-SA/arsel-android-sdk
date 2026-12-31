package sa.arsel.core.testing

import android.content.SharedPreferences
import java.io.File
import java.nio.file.Files
import java.util.Collections

/**
 * In-memory [SharedPreferences] so the real [sa.arsel.core.store.ArselStore] can be exercised
 * on the JVM. `SharedPreferences` is an interface, so implementing it costs nothing at runtime —
 * unlike the mockable `android.jar`, whose concrete implementation throws from every method.
 *
 * [SharedPreferences.Editor.commit] and `apply()` are both visible to the next read, as in the real one.
 */
internal open class FakeSharedPreferences : SharedPreferences {
    /** Synchronized, as the real one is: the app and the worker share a file from different threads. */
    private val values = Collections.synchronizedMap(linkedMapOf<String, Any?>())

    @Volatile private var disk = mapOf<String, Any?>()

    /** What a killed app comes back to: `apply()` may not have reached the disk, `commit()` has. */
    fun afterKill() = FakeSharedPreferences().also { it.values.putAll(disk) }

    /** The app's own files, which outlive a restart as this does. */
    val folder: File by lazy { Files.createTempDirectory("arsel").toFile().also { it.deleteOnExit() } }

    /** Runs after every write, which is where a process may die. */
    var onWrite: () -> Unit = {}

    override fun getAll(): MutableMap<String, *> = LinkedHashMap(values)

    override fun getString(
        key: String,
        defValue: String?,
    ): String? = values[key] as? String ?: defValue

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(
        key: String,
        defValues: MutableSet<String>?,
    ): MutableSet<String>? = values[key] as? MutableSet<String> ?: defValues

    override fun getInt(
        key: String,
        defValue: Int,
    ): Int = values[key] as? Int ?: defValue

    override fun getLong(
        key: String,
        defValue: Long,
    ): Long = values[key] as? Long ?: defValue

    override fun getFloat(
        key: String,
        defValue: Float,
    ): Float = values[key] as? Float ?: defValue

    override fun getBoolean(
        key: String,
        defValue: Boolean,
    ): Boolean = values[key] as? Boolean ?: defValue

    override fun contains(key: String): Boolean = values.containsKey(key)

    override fun edit(): SharedPreferences.Editor = FakeEditor()

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?): Unit = Unit

    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?): Unit = Unit

    private inner class FakeEditor : SharedPreferences.Editor {
        private val pending = linkedMapOf<String, Any?>()
        private val removals = mutableSetOf<String>()
        private var clearAll = false

        override fun putString(
            key: String,
            value: String?,
        ): SharedPreferences.Editor = stage(key, value)

        override fun putStringSet(
            key: String,
            value: MutableSet<String>?,
        ): SharedPreferences.Editor = stage(key, value)

        override fun putInt(
            key: String,
            value: Int,
        ): SharedPreferences.Editor = stage(key, value)

        override fun putLong(
            key: String,
            value: Long,
        ): SharedPreferences.Editor = stage(key, value)

        override fun putFloat(
            key: String,
            value: Float,
        ): SharedPreferences.Editor = stage(key, value)

        override fun putBoolean(
            key: String,
            value: Boolean,
        ): SharedPreferences.Editor = stage(key, value)

        override fun remove(key: String): SharedPreferences.Editor {
            removals += key
            pending -= key
            return this
        }

        override fun clear(): SharedPreferences.Editor {
            clearAll = true
            return this
        }

        override fun commit(): Boolean {
            write()
            disk = LinkedHashMap(values)
            onWrite()
            return true
        }

        override fun apply() {
            write()
            onWrite()
        }

        private fun write() {
            if (clearAll) values.clear()
            removals.forEach { values.remove(it) }
            // A null value is a removal in the real implementation too, not a stored null.
            pending.forEach { (key, value) ->
                if (value == null) values.remove(key) else values[key] = value
            }
            pending.clear()
            removals.clear()
            clearAll = false
        }

        private fun stage(
            key: String,
            value: Any?,
        ): SharedPreferences.Editor {
            pending[key] = value
            removals -= key
            return this
        }
    }
}
