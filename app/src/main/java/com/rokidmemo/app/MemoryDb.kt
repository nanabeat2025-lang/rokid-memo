package com.rokidmemo.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class Utterance(val id: Long, val ts: Long, val text: String)
data class Note(val id: Long, val tsFrom: Long, val tsTo: Long, val text: String)
data class DaySummary(val day: String, val json: String, val createdTs: Long)

/**
 * 기억 저장소.
 *  - utterances : 받아쓴 문장 (원문)
 *  - notes      : 약 2,500자마다 만든 중간 요약 ("Moments")
 *  - summaries  : 하루 요약과 자동 분류(JSON)
 *  - qa         : 기억에 물어본 질문과 답
 */
class MemoryDb private constructor(ctx: Context) :
    SQLiteOpenHelper(ctx, "memory.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE utterances(id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, text TEXT NOT NULL, noted INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE INDEX idx_utt_ts ON utterances(ts)")
        db.execSQL("CREATE TABLE notes(id INTEGER PRIMARY KEY AUTOINCREMENT, ts_from INTEGER NOT NULL, ts_to INTEGER NOT NULL, text TEXT NOT NULL)")
        db.execSQL("CREATE INDEX idx_notes_ts ON notes(ts_from)")
        db.execSQL("CREATE TABLE summaries(day TEXT PRIMARY KEY, json TEXT NOT NULL, created INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE qa(id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, q TEXT NOT NULL, a TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    // ------------------------------------------------------------ utterances

    fun addUtterance(ts: Long, text: String): Long =
        writableDatabase.insert("utterances", null, ContentValues().apply {
            put("ts", ts); put("text", text)
        })

    fun recentUtterances(sinceTs: Long, limit: Int = 200): List<Utterance> =
        query("SELECT id, ts, text FROM utterances WHERE ts >= ? ORDER BY ts ASC LIMIT ?",
            arrayOf(sinceTs.toString(), limit.toString()))

    fun lastUtterances(limit: Int): List<Utterance> =
        query("SELECT id, ts, text FROM utterances ORDER BY ts DESC LIMIT ?", arrayOf(limit.toString())).reversed()

    fun unnotedUtterances(limit: Int = 400): List<Utterance> =
        query("SELECT id, ts, text FROM utterances WHERE noted = 0 ORDER BY ts ASC LIMIT ?", arrayOf(limit.toString()))

    fun markNoted(maxId: Long) {
        writableDatabase.execSQL("UPDATE utterances SET noted = 1 WHERE id <= ? AND noted = 0", arrayOf<Any>(maxId))
    }

    /** 키워드 중 하나라도 들어간 문장 (최신순 limit개를 시간순으로). */
    fun searchUtterances(keywords: List<String>, fromTs: Long, toTs: Long, limit: Int): List<Utterance> {
        if (keywords.isEmpty()) return emptyList()
        val where = keywords.joinToString(" OR ") { "REPLACE(text, ' ', '') LIKE ?" }
        val args = keywords.map { "%" + it.replace(" ", "") + "%" } +
            listOf(fromTs.toString(), toTs.toString(), limit.toString())
        return query("SELECT id, ts, text FROM utterances WHERE ($where) AND ts BETWEEN ? AND ? ORDER BY ts DESC LIMIT ?",
            args.toTypedArray()).reversed()
    }

    fun countUtterances(fromTs: Long, toTs: Long): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM utterances WHERE ts BETWEEN ? AND ?",
            arrayOf(fromTs.toString(), toTs.toString())).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    fun deleteAll() {
        writableDatabase.apply {
            delete("utterances", null, null); delete("notes", null, null)
            delete("summaries", null, null); delete("qa", null, null)
        }
    }

    private fun query(sql: String, args: Array<String>): List<Utterance> =
        readableDatabase.rawQuery(sql, args).use { c ->
            val out = ArrayList<Utterance>(c.count)
            while (c.moveToNext()) out += Utterance(c.getLong(0), c.getLong(1), c.getString(2))
            out
        }

    // ------------------------------------------------------------ notes

    fun addNote(tsFrom: Long, tsTo: Long, text: String) {
        writableDatabase.insert("notes", null, ContentValues().apply {
            put("ts_from", tsFrom); put("ts_to", tsTo); put("text", text)
        })
    }

    fun notesBetween(fromTs: Long, toTs: Long): List<Note> =
        readableDatabase.rawQuery("SELECT id, ts_from, ts_to, text FROM notes WHERE ts_from BETWEEN ? AND ? ORDER BY ts_from ASC",
            arrayOf(fromTs.toString(), toTs.toString())).use { c ->
            val out = ArrayList<Note>()
            while (c.moveToNext()) out += Note(c.getLong(0), c.getLong(1), c.getLong(2), c.getString(3))
            out
        }

    fun searchNotes(keywords: List<String>, fromTs: Long, toTs: Long, limit: Int): List<Note> {
        if (keywords.isEmpty()) return emptyList()
        val where = keywords.joinToString(" OR ") { "REPLACE(text, ' ', '') LIKE ?" }
        val args = keywords.map { "%" + it.replace(" ", "") + "%" } +
            listOf(fromTs.toString(), toTs.toString(), limit.toString())
        return readableDatabase.rawQuery(
            "SELECT id, ts_from, ts_to, text FROM notes WHERE ($where) AND ts_from BETWEEN ? AND ? ORDER BY ts_from DESC LIMIT ?",
            args.toTypedArray()).use { c ->
            val out = ArrayList<Note>()
            while (c.moveToNext()) out += Note(c.getLong(0), c.getLong(1), c.getLong(2), c.getString(3))
            out.reversed()
        }
    }

    // ------------------------------------------------------------ summaries

    fun putSummary(day: String, json: String) {
        writableDatabase.insertWithOnConflict("summaries", null, ContentValues().apply {
            put("day", day); put("json", json); put("created", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getSummary(day: String): DaySummary? =
        readableDatabase.rawQuery("SELECT day, json, created FROM summaries WHERE day = ?", arrayOf(day)).use { c ->
            if (c.moveToFirst()) DaySummary(c.getString(0), c.getString(1), c.getLong(2)) else null
        }

    fun summariesBetween(fromDay: String, toDay: String): List<DaySummary> =
        readableDatabase.rawQuery("SELECT day, json, created FROM summaries WHERE day BETWEEN ? AND ? ORDER BY day ASC",
            arrayOf(fromDay, toDay)).use { c ->
            val out = ArrayList<DaySummary>()
            while (c.moveToNext()) out += DaySummary(c.getString(0), c.getString(1), c.getLong(2))
            out
        }

    // ------------------------------------------------------------ qa

    fun addQa(q: String, a: String) {
        writableDatabase.insert("qa", null, ContentValues().apply {
            put("ts", System.currentTimeMillis()); put("q", q); put("a", a)
        })
    }

    companion object {
        @Volatile private var instance: MemoryDb? = null
        fun get(ctx: Context): MemoryDb =
            instance ?: synchronized(this) {
                instance ?: MemoryDb(ctx.applicationContext).also { instance = it }
            }

        private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.KOREA)
        private val timeFmt = SimpleDateFormat("HH:mm", Locale.KOREA)

        fun dayOf(ts: Long): String = synchronized(dayFmt) { dayFmt.format(Date(ts)) }
        fun timeOf(ts: Long): String = synchronized(timeFmt) { timeFmt.format(Date(ts)) }
        fun parseDay(day: String): Long? =
            runCatching { synchronized(dayFmt) { dayFmt.parse(day)?.time } }.getOrNull()

        /** 그 날 00:00 ~ 23:59:59.999 */
        fun dayRange(day: String): Pair<Long, Long>? {
            val start = parseDay(day) ?: return null
            val cal = Calendar.getInstance().apply { timeInMillis = start; add(Calendar.DAY_OF_MONTH, 1) }
            return start to cal.timeInMillis - 1
        }

        fun today(): String = dayOf(System.currentTimeMillis())
        fun daysAgo(n: Int): String {
            val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_MONTH, -n) }
            return dayOf(cal.timeInMillis)
        }
    }
}
