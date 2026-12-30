package local.hyprwatch

import android.database.sqlite.SQLiteDatabase
import java.io.File

object PhoneBackup {
    @Suppress("UNUSED_PARAMETER")
    fun copyDatabase(database: SQLiteDatabase, to: File) {
        error("Backup is outside the notes host tests")
    }
}
