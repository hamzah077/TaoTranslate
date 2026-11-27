package com.tarjuman.overlay.dict

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * القاموس المدمج: كل مدخل فيه (صيني تقليدي، صيني مبسّط، بينيين، إنجليزي، عربي).
 * الصيني والإنجليزي من CC-CEDICT، والعربي يُدمج بترجمة المعنى الإنجليزي على الجهاز.
 */
class DictionaryDb private constructor(ctx: Context) :
    SQLiteOpenHelper(ctx.applicationContext, "dict.db", null, 1) {

    data class Entry(
        val id: Long,
        val trad: String,
        val simp: String,
        val pinyin: String,
        val english: String,
        val arabic: String?
    )

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE entries(id INTEGER PRIMARY KEY AUTOINCREMENT, trad TEXT NOT NULL, " +
                "simp TEXT NOT NULL, pinyin TEXT NOT NULL, english TEXT NOT NULL, arabic TEXT)"
        )
        db.execSQL("CREATE INDEX idx_simp ON entries(simp)")
        db.execSQL("CREATE INDEX idx_trad ON entries(trad)")
        db.execSQL("CREATE TABLE meta(k TEXT PRIMARY KEY, v TEXT)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS entries")
        db.execSQL("DROP TABLE IF EXISTS meta")
        onCreate(db)
    }

    fun entryCount(): Long = DatabaseUtils.queryNumEntries(readableDatabase, "entries")

    fun mergedCount(): Long =
        DatabaseUtils.queryNumEntries(readableDatabase, "entries", "arabic IS NOT NULL")

    /** أي من الكلمات المرشحة موجود في القاموس (للتقطيع) */
    fun existingWords(candidates: List<String>): Set<String> {
        if (candidates.isEmpty()) return emptySet()
        val q = candidates.joinToString(",") { "?" }
        val args = (candidates + candidates).toTypedArray()
        val found = HashSet<String>()
        readableDatabase.rawQuery(
            "SELECT simp, trad FROM entries WHERE simp IN ($q) OR trad IN ($q)", args
        ).use { c ->
            while (c.moveToNext()) {
                found.add(c.getString(0)); found.add(c.getString(1))
            }
        }
        return found.intersect(candidates.toSet())
    }

    fun lookup(word: String, limit: Int = 3): List<Entry> {
        val out = ArrayList<Entry>()
        readableDatabase.rawQuery(
            "SELECT id, trad, simp, pinyin, english, arabic FROM entries " +
                "WHERE simp = ? OR trad = ? " +
                "ORDER BY (english LIKE 'variant of%' OR english LIKE 'old variant%' " +
                "OR english LIKE 'surname %'), id LIMIT $limit",
            arrayOf(word, word)
        ).use { c -> while (c.moveToNext()) out.add(c.toEntry()) }
        return out
    }

    fun unmerged(limit: Int): List<Entry> {
        val out = ArrayList<Entry>()
        readableDatabase.rawQuery(
            "SELECT id, trad, simp, pinyin, english, arabic FROM entries " +
                "WHERE arabic IS NULL ORDER BY id LIMIT $limit", null
        ).use { c -> while (c.moveToNext()) out.add(c.toEntry()) }
        return out
    }

    fun setArabic(id: Long, arabic: String) {
        val cv = ContentValues().apply { put("arabic", arabic) }
        writableDatabase.update("entries", cv, "id = ?", arrayOf(id.toString()))
    }

    /** كتابة دفعة واحدة داخل معاملة واحدة (بدون أي تعليق coroutine بداخلها) */
    fun setArabicBatch(rows: List<Pair<Long, String>>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val st = db.compileStatement("UPDATE entries SET arabic = ? WHERE id = ?")
            for ((id, ar) in rows) {
                st.clearBindings()
                st.bindString(1, ar)
                st.bindLong(2, id)
                st.executeUpdateDelete()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun setMeta(k: String, v: String) {
        writableDatabase.insertWithOnConflict(
            "meta", null, ContentValues().apply { put("k", k); put("v", v) },
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    private fun android.database.Cursor.toEntry() = Entry(
        getLong(0), getString(1), getString(2), getString(3), getString(4),
        if (isNull(5)) null else getString(5)
    )

    companion object {
        @Volatile private var instance: DictionaryDb? = null
        fun get(ctx: Context): DictionaryDb =
            instance ?: synchronized(this) {
                instance ?: DictionaryDb(ctx).also { instance = it }
            }
    }
}
