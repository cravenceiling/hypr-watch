package android.database

import java.sql.PreparedStatement
import java.sql.ResultSet

class Cursor(private val statement: PreparedStatement, private val result: ResultSet) : AutoCloseable {
    fun moveToFirst(): Boolean = result.next()
    fun moveToNext(): Boolean = result.next()
    fun getColumnIndexOrThrow(name: String): Int = result.findColumn(name) - 1
    fun isNull(index: Int): Boolean = result.getObject(index + 1) == null
    fun getString(index: Int): String = result.getString(index + 1)
    fun getInt(index: Int): Int = result.getInt(index + 1)
    fun getLong(index: Int): Long = result.getLong(index + 1)
    override fun close() {
        result.close()
        statement.close()
    }
}
