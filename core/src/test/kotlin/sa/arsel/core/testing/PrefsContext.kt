package sa.arsel.core.testing

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.io.File

internal class PrefsContext(private val prefs: SharedPreferences) : ContextWrapper(null) {
    override fun getApplicationContext(): Context = this

    override fun getSharedPreferences(
        name: String?,
        mode: Int,
    ): SharedPreferences = prefs

    override fun getNoBackupFilesDir(): File = (prefs as FakeSharedPreferences).folder
}
