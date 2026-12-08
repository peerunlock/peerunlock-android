package org.peerunlock.android

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.net.InetAddress
import uniffi.peerunlock_mobile.Server

internal data class SavedServer(val key: String, val name: String, val pin: String, val direct: String?) {
    fun target() = Server(pin, direct)
    fun validate() {
        require(name.isNotBlank() && name.length <= 80 && name.none(Char::isISOControl)) {
            "Enter a name of up to 80 characters."
        }
        require(pin.matches(Regex("[0-9a-f]{64}"))) { "Enter the verified 64-character lowercase hexadecimal ID." }
        require(direct == null || validSocket(direct)) { "Enter a numeric IPv4:port or [IPv6]:port." }
    }
}

private fun validSocket(value: String): Boolean {
    val host = value.substringBeforeLast(':', "")
    val port = value.substringAfterLast(':')
    if (!port.matches(Regex("[0-9]{1,5}")) || port.toInt() !in 1..65535) return false
    if (host.startsWith('[') && host.endsWith(']')) {
        val ip = host.substring(1, host.length - 1)
        return ':' in ip && ip.matches(Regex("[a-fA-F0-9:.]{2,45}")) &&
            runCatching { InetAddress.getByName(ip) }.isSuccess
    }
    val parts = host.split('.')
    return parts.size == 4 && parts.all {
        it.matches(Regex("0|[1-9][0-9]{0,2}")) && it.toInt() <= 255
    }
}

internal class ServerStore(context: Context, name: String = "servers.db") :
    SQLiteOpenHelper(context, File(context.noBackupFilesDir, name).path, null, 1, {
        throw android.database.sqlite.SQLiteDatabaseCorruptException("Unreadable server database")
    }) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE servers (id TEXT PRIMARY KEY, name TEXT NOT NULL, pin TEXT NOT NULL, direct TEXT)")
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) = error("Unsupported server database")

    fun list(): List<SavedServer> = readableDatabase.rawQuery(
        "SELECT id,name,pin,direct FROM servers ORDER BY name COLLATE NOCASE,id", null
    ).use { rows ->
        buildList {
            while (rows.moveToNext()) {
                add(SavedServer(rows.getString(0), rows.getString(1), rows.getString(2),
                    rows.getString(3)).also { it.validate() })
            }
        }
    }

    fun save(original: SavedServer?, next: SavedServer, confirmedPinChange: Boolean) {
        next.validate()
        val values = ContentValues().apply {
            put("name", next.name)
            put("pin", next.pin)
            put("direct", next.direct)
        }
        if (original == null) {
            values.put("id", next.key)
            writableDatabase.insertOrThrow("servers", null, values)
        } else {
            require(next.key == original.key && (next.pin == original.pin || confirmedPinChange))
            check(writableDatabase.update("servers", values, "id=? AND pin=?",
                arrayOf(original.key, original.pin)) == 1) { "Server pin changed during edit" }
        }
    }

    fun remove(original: SavedServer) {
        check(writableDatabase.delete("servers", "id=? AND pin=?", arrayOf(original.key, original.pin)) == 1)
    }
}
