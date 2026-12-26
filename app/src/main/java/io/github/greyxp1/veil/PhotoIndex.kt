package io.github.greyxp1.veil

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.core.database.sqlite.transaction
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

private const val LIMIT = 1000
private const val MAX_TRIES = 3

// How long the model stays loaded after a search.
private const val REST_MS = 60_000L

// How the model turns the closeness of a picture and a text into the chance that they match.
private const val SCALE = 112.67f
private const val BIAS = -16.77f

// Real matches often score this low, but pictures of anything else score lower still.
private const val MATCH = 0.0002f

// How close photos have to be to count as similar, from -1 to 1.
private const val SIMILAR = 0.4f

// The model rates photos of a cat far lower for "animal" than for "cat", so broad words also look for what they cover.
private val KINDS = mapOf(
    "animal" to listOf("cat", "dog", "bird", "fish", "horse", "rabbit", "insect", "reptile", "cow", "monkey", "bear"),
    "pet" to listOf("cat", "dog", "bird", "fish", "rabbit", "hamster"),
    "vehicle" to listOf("car", "truck", "bus", "motorcycle", "bicycle", "train", "airplane", "boat"),
    "food" to listOf("meal", "pizza", "burger", "fruit", "vegetables", "dessert", "cake", "bread", "meat", "soup", "salad"),
    "plant" to listOf("flower", "tree", "grass", "houseplant"),
)

/** What each photo and video shows and the text in it, kept private to Veil. */
class PhotoIndex private constructor(private val context: Context) :
    SQLiteOpenHelper(context, File(context.noBackupFilesDir, "photos.db").path, null, 2) {
    private class Vectors(val ids: LongArray, val values: FloatArray)

    private val model = Model(context)
    private var vectors: Vectors? = null
    private var words: Model.Words? = null
    private val handler = Handler(Looper.getMainLooper())
    private val rest = Runnable { thread { rest() } }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE photos(id INTEGER PRIMARY KEY, modified INTEGER NOT NULL, vector BLOB, tries INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE VIRTUAL TABLE texts USING fts4(content, tokenize=unicode61)")
        db.execSQL("CREATE TABLE library(version TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        if (old < 2) db.execSQL("ALTER TABLE photos ADD COLUMN tries INTEGER NOT NULL DEFAULT 0")
    }

    /** Drops entries of files that are gone and returns the files that still need one, newest first. */
    fun missing(): List<Media> {
        val db = writableDatabase
        // IDs point to other files once MediaStore rebuilds its database, which also changes its version.
        val version = MediaStore.getVersion(context, MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val known = db.rawQuery("SELECT version FROM library", null).use { if (it.moveToFirst()) it.getString(0) else null }
        if (known != version) db.transaction {
            for (table in listOf("photos", "texts", "library")) delete(table, null, null)
            insert("library", null, ContentValues().apply { put("version", version) })
        }
        val rows = queryMedia(context.contentResolver)
        val done = HashMap<Long, Pair<Long, Int>>()
        db.rawQuery("SELECT id, modified, tries FROM photos", null).use {
            while (it.moveToNext()) done[it.getLong(0)] = it.getLong(1) to it.getInt(2)
        }
        val gone = done.keys - rows.mapTo(HashSet()) { it.id }
        if (gone.isNotEmpty()) db.transaction { gone.forEach { remove(it) } }
        if (gone.isNotEmpty() || known != version) synchronized(this) { vectors = null }
        return rows.filter {
            val entry = done[it.id]
            entry == null || entry.first != it.modified || entry.second in 1 until MAX_TRIES
        }
    }

    private fun SQLiteDatabase.remove(id: Long) {
        delete("photos", "id = $id", null)
        delete("texts", "docid = $id", null)
    }

    /** Saves what [media] shows, or that it can't be read when [vector] is null. */
    fun save(media: Media, vector: FloatArray?, text: String) {
        writableDatabase.transaction {
            remove(media.id)
            insertOrThrow("photos", null, ContentValues().apply {
                put("id", media.id)
                put("modified", media.modified)
                put("vector", vector?.let { ByteBuffer.allocate(it.size * 4).order(ByteOrder.nativeOrder()).apply { asFloatBuffer().put(it) }.array() })
                put("tries", 0)
            })
            if (text.isNotEmpty()) insertOrThrow("texts", null, ContentValues().apply {
                put("docid", media.id)
                put("content", text)
            })
        }
        synchronized(this) { vectors = null }
    }

    /** Records a failed indexing attempt for [media] and returns whether it should be retried later. */
    fun fail(media: Media): Boolean {
        var tries = 1
        writableDatabase.transaction {
            rawQuery("SELECT modified, tries FROM photos WHERE id = ?", arrayOf(media.id.toString())).use {
                if (it.moveToFirst() && it.getLong(0) == media.modified) tries = it.getInt(1) + 1
            }
            remove(media.id)
            insertOrThrow("photos", null, ContentValues().apply {
                put("id", media.id)
                put("modified", media.modified)
                putNull("vector")
                put("tries", tries)
            })
        }
        synchronized(this) { vectors = null }
        return tries < MAX_TRIES
    }

    fun count() = readableDatabase.compileStatement("SELECT COUNT(*) FROM photos WHERE tries = 0 OR tries >= $MAX_TRIES").use { it.simpleQueryForLong().toInt() }

    /** The IDs of photos and videos that show [text] and of those with it written in them, in turn, best and newest first. */
    fun search(text: String): Set<Long> {
        val shown = if (model.ready) shows(text) else emptyList()
        val written = reads(text)
        return (0 until max(shown.size, written.size)).flatMapTo(LinkedHashSet()) { listOfNotNull(shown.getOrNull(it), written.getOrNull(it)) }
    }

    private fun reads(text: String): List<Long> {
        val terms = text.lowercase().split(Regex("[^\\p{L}\\p{M}\\p{N}]+")).filter { it.isNotEmpty() }
        if (terms.isEmpty()) return emptyList()
        fun find(query: String) =
            readableDatabase.rawQuery("SELECT docid FROM texts WHERE texts MATCH ? ORDER BY docid DESC LIMIT $LIMIT", arrayOf(query))
                .use { buildList { while (it.moveToNext()) add(it.getLong(0)) } }
        // The beginning of a word only counts when it isn't one itself, or "cat" would find every "category".
        return find(terms.joinToString(" ")).ifEmpty { find(terms.joinToString(" ") { "$it*" }) }
    }

    @Synchronized
    private fun shows(text: String): List<Long> {
        restLater()
        val describer = words ?: model.Words().also { words = it }
        val queries = (listOf(text) + KINDS[text.lowercase().removeSuffix("s")].orEmpty()).map(describer::describe)
        val size = queries[0].size
        val vectors = vectors ?: load(size).also { vectors = it }
        val chances = FloatArray(vectors.ids.size) { row ->
            val start = row * size
            val closest = queries.maxOf { query ->
                var sum = 0f
                for (i in query.indices) sum += vectors.values[start + i] * query[i]
                sum
            }
            1 / (1 + exp(-(closest * SCALE + BIAS)))
        }
        return chances.indices.filter { chances[it] >= MATCH }.sortedByDescending { chances[it] }.take(LIMIT).map { vectors.ids[it] }
    }

    /** The IDs of photos and videos that look like the one with [id], closest first, or null while it isn't prepared yet. */
    @Synchronized
    fun similar(id: Long): List<Long>? {
        restLater()
        val size = readableDatabase.rawQuery("SELECT length(vector) FROM photos WHERE id = $id AND vector IS NOT NULL", null)
            .use { if (it.moveToFirst()) it.getInt(0) / 4 else return null }
        val (ids, values) = (vectors ?: load(size).also { vectors = it }).run { ids to values }
        // Photos all share some of their description, so only how they differ from the average is compared.
        val average = FloatArray(size)
        for (i in values.indices) average[i % size] += values[i] / ids.size
        val start = ids.indexOf(id) * size
        val own = FloatArray(size) { values[start + it] - average[it] }
        val closeness = FloatArray(ids.size) { row ->
            var product = 0f
            var length = 0f
            for (i in own.indices) {
                val value = values[row * size + i] - average[i]
                product += value * own[i]
                length += value * value
            }
            product / sqrt(length)
        }
        val needed = SIMILAR * closeness[start / size]
        return ids.indices.filter { closeness[it] >= needed && ids[it] != id }.sortedByDescending { closeness[it] }.take(LIMIT).map { ids[it] }
    }

    private fun restLater() {
        handler.removeCallbacks(rest)
        handler.postDelayed(rest, REST_MS)
    }

    private fun load(size: Int): Vectors = readableDatabase.rawQuery("SELECT id, vector FROM photos WHERE vector IS NOT NULL", null).use {
        val ids = LongArray(it.count)
        val values = FloatArray(it.count * size)
        while (it.moveToNext()) {
            ids[it.position] = it.getLong(0)
            ByteBuffer.wrap(it.getBlob(1)).order(ByteOrder.nativeOrder()).asFloatBuffer().get(values, it.position * size, size)
        }
        Vectors(ids, values)
    }

    /** Frees the memory that searching takes. */
    @Synchronized
    private fun rest() {
        words?.close()
        words = null
        vectors = null
    }

    companion object {
        private var instance: PhotoIndex? = null

        @Synchronized
        fun get(context: Context) = instance ?: PhotoIndex(context.applicationContext).also { instance = it }
    }
}
