package com.goreecloud.notify.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.SQLException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.goreecloud.notify.net.Alert
import com.goreecloud.notify.receive.AlertInbox
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.util.UUID

data class StoredAlert(val alert: Alert, val read: Boolean)

/**
 * This phone's copy of the inbox. The server keeps the original, so only the newest alerts
 * stay here. Private to the app and left out of phone backups.
 */
class AlertStore(context: Context, name: String? = "alerts.db") : SQLiteOpenHelper(context, name, null, 1), AlertInbox {
    private val version = MutableStateFlow(0)

    /** Changes whenever the stored alerts do. */
    val changes: StateFlow<Int> = version

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE alert(id TEXT PRIMARY KEY, seq INTEGER NOT NULL, topic TEXT NOT NULL, payload TEXT NOT NULL, " +
                "created INTEGER NOT NULL, publisher TEXT NOT NULL, publisher_name TEXT, " +
                "read INTEGER NOT NULL DEFAULT 0, announced INTEGER NOT NULL DEFAULT 0)",
        )
        db.execSQL("CREATE INDEX alert_seq ON alert(seq)")
        db.execSQL("CREATE TABLE position(one INTEGER PRIMARY KEY CHECK(one=1), after INTEGER NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    override fun cursor(): Long? = guarded {
        readableDatabase.rawQuery("SELECT after FROM position", null).use { if (it.moveToFirst()) it.getLong(0) else null }
    }

    override fun keepPage(alerts: List<Alert>, next: Long, asRead: Boolean) = guarded {
        change {
            alerts.forEach { insert(it, if (asRead) OLD else UNREAD) }
            insertWithOnConflict("position", null, ContentValues().apply { put("one", 1); put("after", next) }, SQLiteDatabase.CONFLICT_REPLACE)
            trim()
        }
    }

    override fun keep(alert: Alert): Boolean = guarded {
        change {
            insert(alert, UNREAD)
            // The first look at the inbox takes everything there for old. What is delivered now is not. What the person has read stays read.
            execSQL("UPDATE alert SET read=$UNREAD WHERE id=? AND announced=0 AND read=$OLD", arrayOf(alert.id.toString()))
            trim()
        }
        readableDatabase.rawQuery("SELECT announced FROM alert WHERE id=?", arrayOf(alert.id.toString()))
            .use { it.moveToFirst() && it.getInt(0) == 0 }
    }

    override fun markAnnounced(id: UUID) = guarded {
        change { execSQL("UPDATE alert SET announced=1 WHERE id=?", arrayOf(id.toString())) }
    }

    fun newest(limit: Int = 500): List<StoredAlert> =
        readableDatabase.rawQuery("$SELECT ORDER BY seq DESC LIMIT $limit", null).use { rows ->
            buildList { while (rows.moveToNext()) add(rows.stored()) }
        }

    fun find(id: UUID): StoredAlert? =
        readableDatabase.rawQuery("$SELECT WHERE id=?", arrayOf(id.toString())).use { if (it.moveToFirst()) it.stored() else null }

    fun markRead(id: UUID) = change { execSQL("UPDATE alert SET read=$READ WHERE id=?", arrayOf(id.toString())) }
    fun markAllRead() = change { execSQL("UPDATE alert SET read=$READ WHERE read<>$READ") }

    fun erase() = change {
        delete("alert", null, null)
        delete("position", null, null)
    }

    private fun SQLiteDatabase.insert(alert: Alert, read: Int) {
        insertWithOnConflict(
            "alert", null,
            ContentValues().apply {
                put("id", alert.id.toString())
                put("seq", alert.sequence)
                put("topic", alert.topic)
                put("payload", alert.payload.toString())
                put("created", alert.created.toEpochMilli())
                put("publisher", alert.publisherId.toString())
                put("publisher_name", alert.publisherName)
                put("read", read)
            },
            SQLiteDatabase.CONFLICT_IGNORE,
        )
    }

    private fun SQLiteDatabase.trim() =
        execSQL("DELETE FROM alert WHERE seq <= (SELECT seq FROM alert ORDER BY seq DESC LIMIT 1 OFFSET $KEEP)")

    private fun change(block: SQLiteDatabase.() -> Unit) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.block()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        version.update { it + 1 }
    }

    /** The receiver treats a full disk like a lost connection: it does not confirm, and tries again. */
    private fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (e: SQLException) {
        throw IOException("Alert storage failed: ${e.javaClass.simpleName}")
    }

    private fun Cursor.stored() = StoredAlert(
        Alert(
            UUID.fromString(getString(0)), getLong(1), getString(2), JSONObject(getString(3)), Instant.ofEpochMilli(getLong(4)),
            UUID.fromString(getString(5)), if (isNull(6)) null else getString(6),
        ),
        getInt(7) != UNREAD,
    )

    companion object {
        const val KEEP = 5000
        private const val UNREAD = 0
        private const val READ = 1

        /** Shown as read, although nobody has read it: it was there before this phone. */
        private const val OLD = 2
        private const val SELECT = "SELECT id,seq,topic,payload,created,publisher,publisher_name,read FROM alert"
    }
}
