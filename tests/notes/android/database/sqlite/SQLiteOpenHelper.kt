package android.database.sqlite

import android.content.Context

@Suppress("UNUSED_PARAMETER")
abstract class SQLiteOpenHelper(context: Context, name: String, factory: Any?, version: Int) : AutoCloseable {
    private var database: SQLiteDatabase? = null
    fun setWriteAheadLoggingEnabled(enabled: Boolean) {}
    open fun onConfigure(db: SQLiteDatabase) {}
    abstract fun onCreate(db: SQLiteDatabase)
    abstract fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int)
    open fun getWritableDatabase(): SQLiteDatabase {
        return database ?: SQLiteDatabase().also {
            onConfigure(it)
            onCreate(it)
            database = it
        }
    }
    open fun getReadableDatabase(): SQLiteDatabase = getWritableDatabase()
    @get:JvmName("writableDatabaseValue")
    val writableDatabase: SQLiteDatabase get() = getWritableDatabase()
    @get:JvmName("readableDatabaseValue")
    val readableDatabase: SQLiteDatabase get() = getReadableDatabase()
    override fun close() {
        database?.close()
    }
}
