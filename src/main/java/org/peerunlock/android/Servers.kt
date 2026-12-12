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

internal class ServerStore(context: Context, name: String = "servers.db",
                           private val legacyPending: List<String>? = null) :
    SQLiteOpenHelper(context, File(context.noBackupFilesDir, name).path, null, 3, {
        throw android.database.sqlite.SQLiteDatabaseCorruptException("Unreadable server database")
    }), CredentialRecords {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE servers (id TEXT PRIMARY KEY, name TEXT NOT NULL, pin TEXT NOT NULL, direct TEXT)")
        createCredentials(db)
        addHistory(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        check(old in 1..2 && new == 3)
        if (old == 1) createCredentials(db)
        addHistory(db)
        // Import the old Activity marker only into its original enrollment, in the
        // migration transaction. A stale saved bundle cannot overwrite a later outcome.
        if (legacyPending?.size == 2) {
            db.execSQL("UPDATE servers SET outcome=?, outcome_at=? WHERE id=? AND pin=?",
                arrayOf<Any>(UnlockResult.Unconfirmed.code, System.currentTimeMillis(), legacyPending[0], legacyPending[1]))
        }
    }

    private fun addHistory(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE servers ADD COLUMN outcome TEXT")
        db.execSQL("ALTER TABLE servers ADD COLUMN outcome_at INTEGER")
    }

    fun history(): Map<String, UnlockHistory> = readableDatabase.rawQuery(
        "SELECT id,outcome,outcome_at FROM servers WHERE outcome IS NOT NULL", null
    ).use { rows ->
        buildMap {
            while (rows.moveToNext()) put(rows.getString(0),
                UnlockHistory(UnlockResult.decode(rows.getString(1)), rows.getLong(2)))
        }
    }

    fun setHistory(server: SavedServer, history: UnlockHistory?) {
        val values = ContentValues().apply {
            put("outcome", history?.result?.code)
            put("outcome_at", history?.at)
        }
        check(writableDatabase.update("servers", values, "id=? AND pin=?", arrayOf(server.key, server.pin)) == 1)
    }

    private fun createCredentials(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE credentials (
            server TEXT PRIMARY KEY NOT NULL REFERENCES servers(id) ON DELETE CASCADE,
            nonce BLOB NOT NULL, ciphertext BLOB NOT NULL, verified INTEGER NOT NULL DEFAULT 0)""")
        db.execSQL("""CREATE TRIGGER forget_changed_pin AFTER UPDATE OF pin ON servers
            WHEN NEW.pin != OLD.pin BEGIN DELETE FROM credentials WHERE server=OLD.id; END""")
    }

    override fun onConfigure(db: SQLiteDatabase) = db.setForeignKeyConstraintsEnabled(true)

    override fun credentialStates(): Map<String, Boolean> = readableDatabase.rawQuery("SELECT server,verified FROM credentials", null).use {
        buildMap { while (it.moveToNext()) put(it.getString(0), it.getInt(1) != 0) }
    }

    override fun verification(id: String): Boolean? = readableDatabase.rawQuery(
        "SELECT verified FROM credentials WHERE server=?", arrayOf(id)
    ).use { if (it.moveToFirst()) it.getInt(0) != 0 else null }

    fun envelope(id: String): Envelope = readableDatabase.rawQuery(
        """SELECT CASE WHEN typeof(nonce)='blob' AND length(nonce)=12 THEN nonce END,
            CASE WHEN typeof(ciphertext)='blob' AND length(ciphertext) BETWEEN 17 AND 271 THEN ciphertext END
            FROM credentials WHERE server=?""", arrayOf(id)
    ).use {
        check(it.moveToFirst())
        if (it.isNull(0) || it.isNull(1)) throw UnusableCredential()
        Envelope(it.getBlob(0), it.getBlob(1))
    }

    override fun insertCredential(server: SavedServer, envelope: Envelope) {
        writableDatabase.compileStatement("""INSERT INTO credentials(server,nonce,ciphertext)
            SELECT id,?,? FROM servers WHERE id=? AND pin=?""").use {
            it.bindBlob(1, envelope.nonce)
            it.bindBlob(2, envelope.ciphertext)
            it.bindString(3, server.key)
            it.bindString(4, server.pin)
            check(it.executeInsert() != -1L)
        }
    }

    override fun verifyCredential(id: String) {
        val values = ContentValues().apply { put("verified", 1) }
        check(writableDatabase.update("credentials", values, "server=?", arrayOf(id)) == 1)
    }

    override fun deleteCredential(id: String) {
        writableDatabase.delete("credentials", "server=?", arrayOf(id))
    }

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
            if (next.pin != original.pin) {
                values.putNull("outcome")
                values.putNull("outcome_at")
            }
            check(writableDatabase.update("servers", values, "id=? AND pin=?",
                arrayOf(original.key, original.pin)) == 1) { "Server pin changed during edit" }
        }
    }

    fun remove(original: SavedServer) {
        check(writableDatabase.delete("servers", "id=? AND pin=?", arrayOf(original.key, original.pin)) == 1)
    }
}
