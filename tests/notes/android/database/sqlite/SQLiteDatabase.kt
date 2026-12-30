package android.database.sqlite

import android.content.ContentValues
import android.database.Cursor
import java.sql.DriverManager

/** Android's small NotesStore database contract, backed by real SQLite on the host. */
class SQLiteDatabase : AutoCloseable {
    val connection = DriverManager.getConnection("jdbc:sqlite::memory:")

    fun execSQL(sql: String) {
        connection.createStatement().use { it.execute(sql) }
    }

    fun rawQuery(sql: String, args: Array<String>?): Cursor {
        val statement = connection.prepareStatement(sql)
        args?.forEachIndexed { i, value -> statement.setString(i + 1, value) }
        return Cursor(statement, statement.executeQuery())
    }

    fun insertOrThrow(table: String, nullColumnHack: String?, values: ContentValues): Long =
        insertWithOnConflict(table, nullColumnHack, values, 0)

    @Suppress("UNUSED_PARAMETER")
    fun insertWithOnConflict(table: String, nullColumnHack: String?, values: ContentValues, conflict: Int): Long {
        val verb = if (conflict == CONFLICT_REPLACE) "INSERT OR REPLACE" else "INSERT"
        val sql = "$verb INTO $table (${values.keys.joinToString()}) VALUES (${values.keys.joinToString { "?" }})"
        connection.prepareStatement(sql).use { s ->
            values.values.forEachIndexed { i, value -> s.setObject(i + 1, value) }
            s.executeUpdate()
        }
        return connection.createStatement().use { s ->
            s.executeQuery("SELECT last_insert_rowid()").use { r ->
                r.next()
                r.getLong(1)
            }
        }
    }

    fun update(table: String, values: ContentValues, where: String, args: Array<String>): Int =
        connection.prepareStatement("UPDATE $table SET ${values.keys.joinToString { "$it=?" }} WHERE $where").use { s ->
            (values.values.toList() + args).forEachIndexed { i, value -> s.setObject(i + 1, value) }
            s.executeUpdate()
        }

    fun delete(table: String, where: String, args: Array<String>): Int =
        connection.prepareStatement("DELETE FROM $table WHERE $where").use { s ->
            args.forEachIndexed { i, value -> s.setString(i + 1, value) }
            s.executeUpdate()
        }

    override fun close() = connection.close()
    companion object {
        const val CONFLICT_REPLACE = 5
    }
}
