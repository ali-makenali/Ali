package ir.barbarg.auto.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/**
 * Device-local durable store. Records are separated by domain and keyed by a
 * stable business key (for example vehicle plate or driver national code).
 * There is deliberately no 20-record ceiling.
 */
class LocalDatabase(context: Context) : SQLiteOpenHelper(context, "barbarg_local.db", null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE local_records (
                record_type TEXT NOT NULL,
                record_key TEXT NOT NULL,
                payload TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY(record_type, record_key)
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX idx_local_records_type ON local_records(record_type)")
        db.execSQL("""
            CREATE TABLE auth_profiles (
                national_code TEXT PRIMARY KEY,
                account_type TEXT NOT NULL,
                mobile TEXT NOT NULL,
                display_name TEXT NOT NULL DEFAULT '',
                verified_at INTEGER NOT NULL
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE bol_history (
                trace_code TEXT PRIMARY KEY,
                request_json TEXT NOT NULL,
                response_json TEXT NOT NULL,
                status TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
        """.trimIndent())
        createAttemptsTable(db)
    }

    private fun createAttemptsTable(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS bol_attempts (
                fingerprint TEXT PRIMARY KEY,
                status TEXT NOT NULL,
                driver_national TEXT NOT NULL DEFAULT '',
                summary TEXT NOT NULL DEFAULT '',
                trace_code TEXT NOT NULL DEFAULT '',
                trace_source TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
        """.trimIndent())
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Migrations only add; user data is never dropped.
        if (oldVersion < 2) createAttemptsTable(db)
    }

    // ---------- issuance attempts (duplicate protection + honest status) ----------
    // Statuses: STARTED (automation launched), AWAITING_FINAL_CONFIRM (form filled, user must confirm in
    // the official app), ISSUED (a tracking code was confirmed by the user), CANCELLED, FAILED.
    // ISSUED is never set by this app on its own: only recordTrace() does it, from a user-confirmed code.

    @Synchronized
    fun attemptFor(fingerprint: String): JSONObject? =
        readableDatabase.rawQuery(
            "SELECT status,driver_national,summary,trace_code,trace_source,created_at,updated_at FROM bol_attempts WHERE fingerprint=?",
            arrayOf(fingerprint)
        ).use { c ->
            if (!c.moveToFirst()) null else JSONObject()
                .put("fingerprint", fingerprint).put("status", c.getString(0))
                .put("driverNational", c.getString(1)).put("summary", c.getString(2))
                .put("traceCode", c.getString(3)).put("traceSource", c.getString(4))
                .put("createdAt", c.getLong(5)).put("updatedAt", c.getLong(6))
        }

    /** Active = blocks a new attempt with the same fingerprint. Old unfinished attempts expire after 12 hours. */
    @Synchronized
    fun activeAttempt(fingerprint: String, now: Long = System.currentTimeMillis()): JSONObject? {
        val a = attemptFor(fingerprint) ?: return null
        return when (a.optString("status")) {
            "ISSUED" -> a
            "STARTED", "AWAITING_FINAL_CONFIRM" ->
                if (now - a.optLong("updatedAt") < ATTEMPT_TTL_MS) a else null
            else -> null
        }
    }

    @Synchronized
    fun startAttempt(fingerprint: String, driverNational: String, summary: String): Boolean {
        if (activeAttempt(fingerprint) != null) return false
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("fingerprint", fingerprint); put("status", "STARTED")
            put("driver_national", driverNational); put("summary", summary)
            put("trace_code", ""); put("trace_source", "")
            put("created_at", now); put("updated_at", now)
        }
        return writableDatabase.insertWithOnConflict("bol_attempts", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L
    }

    @Synchronized
    fun setAttemptStatus(fingerprint: String, status: String): Boolean {
        require(status in setOf("STARTED", "AWAITING_FINAL_CONFIRM", "CANCELLED", "FAILED"))
        val values = ContentValues().apply { put("status", status); put("updated_at", System.currentTimeMillis()) }
        // An ISSUED attempt is final and can't be moved back.
        return writableDatabase.update("bol_attempts", values, "fingerprint=? AND status<>'ISSUED'", arrayOf(fingerprint)) > 0
    }

    /** Marks ISSUED only with a non-blank tracking code that the user has confirmed. */
    @Synchronized
    fun recordTrace(fingerprint: String, traceCode: String, source: String): Boolean {
        require(traceCode.isNotBlank())
        val usedElsewhere = readableDatabase.rawQuery(
            "SELECT 1 FROM bol_attempts WHERE trace_code=? AND fingerprint<>? LIMIT 1",
            arrayOf(traceCode, fingerprint)
        ).use { it.moveToFirst() }
        if (usedElsewhere) return false
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("status", "ISSUED"); put("trace_code", traceCode); put("trace_source", source); put("updated_at", now)
        }
        val updated = writableDatabase.update("bol_attempts", values, "fingerprint=?", arrayOf(fingerprint)) > 0
        if (updated) {
            val attempt = attemptFor(fingerprint)
            saveBol(traceCode, JSONObject().put("fingerprint", fingerprint).put("summary", attempt?.optString("summary").orEmpty()),
                JSONObject().put("source", source).put("confirmedByUser", true), "ISSUED")
        }
        return updated
    }

    @Synchronized
    fun listAttempts(limit: Int = 50): JSONArray {
        val result = JSONArray()
        readableDatabase.rawQuery(
            "SELECT fingerprint,status,driver_national,summary,trace_code,trace_source,created_at,updated_at FROM bol_attempts ORDER BY updated_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                result.put(JSONObject().put("fingerprint", c.getString(0)).put("status", c.getString(1))
                    .put("driverNational", c.getString(2)).put("summary", c.getString(3))
                    .put("traceCode", c.getString(4)).put("traceSource", c.getString(5))
                    .put("createdAt", c.getLong(6)).put("updatedAt", c.getLong(7)))
            }
        }
        return result
    }

    private companion object {
        const val ATTEMPT_TTL_MS = 12L * 60L * 60L * 1000L
    }

    @Synchronized
    fun put(type: String, key: String, payload: JSONObject): Boolean {
        require(type in setOf("vehicle", "driver", "cargo", "route", "bol", "baseinfo"))
        require(key.isNotBlank())
        val now = System.currentTimeMillis()
        val db = writableDatabase
        val existing = db.rawQuery(
            "SELECT created_at FROM local_records WHERE record_type=? AND record_key=?",
            arrayOf(type, key)
        ).use { if (it.moveToFirst()) it.getLong(0) else now }
        val values = ContentValues().apply {
            put("record_type", type)
            put("record_key", key)
            put("payload", payload.toString())
            put("created_at", existing)
            put("updated_at", now)
        }
        return db.insertWithOnConflict("local_records", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L
    }

    @Synchronized
    fun get(type: String, key: String): JSONObject? {
        require(type in setOf("vehicle", "driver", "cargo", "route", "bol", "baseinfo"))
        return readableDatabase.rawQuery(
            "SELECT payload FROM local_records WHERE record_type=? AND record_key=? LIMIT 1",
            arrayOf(type, key)
        ).use { if (it.moveToFirst()) JSONObject(it.getString(0)) else null }
    }

    @Synchronized
    fun all(type: String): JSONArray {
        require(type in setOf("vehicle", "driver", "cargo", "route", "bol"))
        val result = JSONArray()
        readableDatabase.rawQuery(
            "SELECT record_key,payload,created_at,updated_at FROM local_records WHERE record_type=? ORDER BY updated_at DESC",
            arrayOf(type)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.put(JSONObject()
                    .put("key", cursor.getString(0))
                    .put("data", JSONObject(cursor.getString(1)))
                    .put("createdAt", cursor.getLong(2))
                    .put("updatedAt", cursor.getLong(3)))
            }
        }
        return result
    }

    @Synchronized
    fun delete(type: String, key: String): Boolean {
        require(type in setOf("vehicle", "driver", "cargo", "route", "bol"))
        return writableDatabase.delete(
            "local_records", "record_type=? AND record_key=?", arrayOf(type, key)
        ) > 0
    }

    @Synchronized
    fun saveVerifiedProfile(nationalCode: String, accountType: String, mobile: String, name: String = "") {
        require(accountType == "driver" || accountType == "company")
        val values = ContentValues().apply {
            put("national_code", nationalCode)
            put("account_type", accountType)
            put("mobile", mobile)
            put("display_name", name)
            put("verified_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("auth_profiles", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun isProfileVerified(nationalCode: String, mobile: String): Boolean {
        return readableDatabase.rawQuery(
            "SELECT 1 FROM auth_profiles WHERE national_code=? AND mobile=? LIMIT 1",
            arrayOf(nationalCode, mobile)
        ).use { it.moveToFirst() }
    }

    @Synchronized
    fun saveBolFailure(request: JSONObject, response: JSONObject) {
        val now = System.currentTimeMillis()
        val localId = "FAILED-$now"
        val values = ContentValues().apply {
            put("trace_code", localId)
            put("request_json", request.toString())
            put("response_json", response.toString())
            put("status", "FAILED")
            put("created_at", now)
            put("updated_at", now)
        }
        writableDatabase.insertWithOnConflict("bol_history", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun bolHistory(): JSONArray {
        val result = JSONArray()
        readableDatabase.rawQuery(
            "SELECT trace_code,status,response_json,created_at FROM bol_history ORDER BY created_at DESC LIMIT 100",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.put(JSONObject()
                    .put("traceCode", cursor.getString(0))
                    .put("status", cursor.getString(1))
                    .put("response", JSONObject(cursor.getString(2)))
                    .put("createdAt", cursor.getLong(3)))
            }
        }
        return result
    }

    @Synchronized
    fun latestIssuedTrace(): String {
        return readableDatabase.rawQuery(
            "SELECT trace_code FROM bol_history WHERE status='ISSUED' ORDER BY created_at DESC LIMIT 1",
            null
        ).use { if (it.moveToFirst()) it.getString(0) else "" }
    }

    @Synchronized
    fun saveBol(traceCode: String, request: JSONObject, response: JSONObject, status: String) {
        require(traceCode.isNotBlank())
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("trace_code", traceCode)
            put("request_json", request.toString())
            put("response_json", response.toString())
            put("status", status)
            put("created_at", now)
            put("updated_at", now)
        }
        writableDatabase.insertWithOnConflict("bol_history", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }
}
