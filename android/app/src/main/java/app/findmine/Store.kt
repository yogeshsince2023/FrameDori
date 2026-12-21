package app.findmine

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.BitmapFactory
import java.nio.ByteBuffer

class Hit(val id: String, val name: String, val score: Float)
class FaceRow(val rowid: Long, val file: String, val feature: FloatArray, val size: Float)
class Person(val files: List<String>, val centroid: FloatArray, val coverRow: Long, val faces: Int)

/** One small database per source: a thumbnail per photo and a face fingerprint (plus a tiny face picture) per face. Photos are not kept. */
class Store(ctx: Context, folderId: String) :
    SQLiteOpenHelper(ctx, "folder_$folderId.db", null, 5) {
    override fun onCreate(db: SQLiteDatabase) {
        // exact = 1 when ratio was read from the original photo, 0 when it came from the thumbnail (refreshed in the background)
        db.execSQL("CREATE TABLE file(id TEXT PRIMARY KEY, name TEXT, thumb BLOB, ratio REAL, exact INTEGER DEFAULT 0)")
        db.execSQL("CREATE TABLE face(file TEXT, feature BLOB, size REAL, front INTEGER, crop BLOB)")
        db.execSQL("CREATE INDEX face_file ON face(file)")
        db.execSQL("CREATE TABLE person_name(name TEXT, feature BLOB)")
    }
    override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {
        if (o < 2) db.execSQL("ALTER TABLE face ADD COLUMN crop BLOB")
        if (o < 3) {   // photos scanned before shapes were stored: the thumbnail has the same shape as the original
            db.execSQL("ALTER TABLE file ADD COLUMN ratio REAL")
            val box = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val ids = ArrayList<String>(); val ratios = ArrayList<Float>()
            db.rawQuery("SELECT id,thumb FROM file", null).use { c ->
                while (c.moveToNext()) {
                    val b = c.getBlob(1) ?: continue
                    BitmapFactory.decodeByteArray(b, 0, b.size, box)
                    if (box.outHeight > 0) { ids.add(c.getString(0)); ratios.add(box.outWidth.toFloat() / box.outHeight) }
                }
            }
            ids.forEachIndexed { i, id -> db.execSQL("UPDATE file SET ratio=? WHERE id=?", arrayOf<Any>(ratios[i], id)) }
        }
        if (o < 4) db.execSQL("CREATE TABLE person_name(name TEXT, feature BLOB)")
        if (o < 5) db.execSQL("ALTER TABLE file ADD COLUMN exact INTEGER DEFAULT 0")
    }

    /** Photos whose shape still comes from the thumbnail. */
    @Synchronized fun unrefreshed(): List<String> =
        readableDatabase.rawQuery("SELECT id FROM file WHERE exact IS NOT 1", null).use { c ->
            val l = ArrayList<String>(); while (c.moveToNext()) l.add(c.getString(0)); l }

    /** Stores shapes read from the original photos; faces and names are not touched. */
    @Synchronized fun setRatios(found: Map<String, Float>) {
        val db = writableDatabase
        db.beginTransaction()
        try { for ((id, r) in found) db.execSQL("UPDATE file SET ratio=?, exact=1 WHERE id=?", arrayOf<Any>(r, id)); db.setTransactionSuccessful() }
        finally { db.endTransaction() }
    }

    /** Names the user gave people, each with the average face it was given for (people are regrouped on every scan, so a name follows the face, not a list position). */
    @Synchronized fun names(): List<Pair<String, FloatArray>> =
        readableDatabase.rawQuery("SELECT name,feature FROM person_name", null).use { c ->
            val l = ArrayList<Pair<String, FloatArray>>(); while (c.moveToNext()) l.add(c.getString(0) to unpack(c.getBlob(1))); l }

    /** Gives the person with this average face a name; a blank name takes the name away. */
    @Synchronized fun rename(centroid: FloatArray, name: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val old = db.rawQuery("SELECT rowid,feature FROM person_name", null).use { c ->
                val l = ArrayList<Long>(); while (c.moveToNext()) if (dot(centroid, unpack(c.getBlob(1))) >= 0.7f) l.add(c.getLong(0)); l }
            for (r in old) db.delete("person_name", "rowid=?", arrayOf(r.toString()))
            if (name.isNotBlank()) db.insert("person_name", null, ContentValues().apply { put("name", name.trim()); put("feature", pack(centroid)) })
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    @Synchronized fun has(id: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM file WHERE id=?", arrayOf(id)).use { it.moveToFirst() }

    /** width / height of every scanned photo, for the shape filter. */
    @Synchronized fun ratios(): Map<String, Float> =
        readableDatabase.rawQuery("SELECT id,ratio FROM file WHERE ratio IS NOT NULL", null).use { c ->
            val m = HashMap<String, Float>(c.count * 2); while (c.moveToNext()) m[c.getString(0)] = c.getFloat(1); m }

    @Synchronized fun ratioInfo(id: String): Pair<Float?, Boolean> =
        readableDatabase.rawQuery("SELECT ratio,exact FROM file WHERE id=?", arrayOf(id)).use { c ->
            if (c.moveToFirst()) (if (c.isNull(0)) null else c.getFloat(0)) to (c.getInt(1) == 1) else null to false
        }

    @Synchronized fun faceFeatures(file: String): List<FloatArray> =
        readableDatabase.rawQuery("SELECT feature FROM face WHERE file=?", arrayOf(file)).use { c ->
            val out = ArrayList<FloatArray>(); while (c.moveToNext()) out.add(unpack(c.getBlob(0))); out }

    @Synchronized fun add(id: String, name: String, thumb: ByteArray, faces: List<Face>, ratio: Float, exact: Boolean) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertWithOnConflict("file", null, ContentValues().apply {
                put("id", id); put("name", name); put("thumb", thumb); put("ratio", ratio); put("exact", if (exact) 1 else 0)
            }, SQLiteDatabase.CONFLICT_REPLACE)
            db.delete("face", "file=?", arrayOf(id))
            for (f in faces) db.insert("face", null, ContentValues().apply {
                put("file", id); put("feature", pack(f.feature)); put("size", f.size); put("front", if (f.front) 1 else 0)
                f.crop?.let { put("crop", it) }
            })
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    @Synchronized fun counts(): Pair<Int, Int> {
        val files = readableDatabase.rawQuery("SELECT count(*) FROM file", null).use { it.moveToFirst(); it.getInt(0) }
        val faces = readableDatabase.rawQuery("SELECT count(*) FROM face", null).use { it.moveToFirst(); it.getInt(0) }
        return files to faces
    }

    /** Photos whose best face is at least `threshold` close to any reference face, closest first. */
    @Synchronized fun match(refs: List<FloatArray>, threshold: Float): List<Hit> {
        val best = HashMap<String, Float>()
        readableDatabase.rawQuery("SELECT file,feature FROM face", null).use { c ->
            while (c.moveToNext()) {
                val f = unpack(c.getBlob(1))
                val s = refs.maxOf { dot(it, f) }
                if (s >= threshold && s > (best[c.getString(0)] ?: -1f)) best[c.getString(0)] = s
            }
        }
        val names = HashMap<String, String>()
        readableDatabase.rawQuery("SELECT id,name FROM file", null).use { c -> while (c.moveToNext()) names[c.getString(0)] = c.getString(1) }
        return best.map { Hit(it.key, names[it.key] ?: it.key, it.value) }.sortedByDescending { it.score }
    }

    /** Forgets photos that are no longer in the source (deleted or moved). */
    @Synchronized fun prune(keep: Set<String>): Int {
        val db = writableDatabase
        val gone = db.rawQuery("SELECT id FROM file", null).use { c -> val l = ArrayList<String>(); while (c.moveToNext()) if (c.getString(0) !in keep) l.add(c.getString(0)); l }
        db.beginTransaction()
        try { for (id in gone) { db.delete("file", "id=?", arrayOf(id)); db.delete("face", "file=?", arrayOf(id)) }; db.setTransactionSuccessful() } finally { db.endTransaction() }
        return gone.size
    }

    /** The face in this photo that looks most like the reference faces (used by "This is me"). */
    @Synchronized fun faceFor(file: String, refs: List<FloatArray>): FloatArray? =
        readableDatabase.rawQuery("SELECT feature FROM face WHERE file=?", arrayOf(file)).use { c ->
            var best: FloatArray? = null; var bs = -1f
            while (c.moveToNext()) { val f = unpack(c.getBlob(0)); val s = refs.maxOfOrNull { dot(it, f) } ?: 0f; if (s > bs) { bs = s; best = f } }
            best }

    /** Every scanned photo, in the order it was scanned. */
    @Synchronized fun all(): List<Hit> =
        readableDatabase.rawQuery("SELECT id,name FROM file ORDER BY rowid", null).use { c ->
            val out = ArrayList<Hit>(); while (c.moveToNext()) out.add(Hit(c.getString(0), c.getString(1), 0f)); out }

    @Synchronized fun thumb(id: String): ByteArray? =
        readableDatabase.rawQuery("SELECT thumb FROM file WHERE id=?", arrayOf(id)).use { if (it.moveToFirst()) it.getBlob(0) else null }

    @Synchronized fun crop(rowid: Long): ByteArray? =
        readableDatabase.rawQuery("SELECT crop FROM face WHERE rowid=?", arrayOf(rowid.toString())).use { if (it.moveToFirst()) it.getBlob(0) else null }

    @Synchronized private fun faceRows(): List<FaceRow> =
        readableDatabase.rawQuery("SELECT rowid,file,feature,size FROM face", null).use { c ->
            val out = ArrayList<FaceRow>()
            while (c.moveToNext()) out.add(FaceRow(c.getLong(0), c.getString(1), unpack(c.getBlob(2)), c.getFloat(3)))
            out }

    /** Groups faces into people by their average face, as the Windows app does. Only people in two or more photos are kept. */
    fun people(): List<Person> {
        class Cl(var sum: FloatArray, var cen: FloatArray, val files: HashSet<String>, val cover: Long, var n: Int)
        val cls = ArrayList<Cl>()
        for (r in faceRows().filter { it.size >= 32 }.sortedByDescending { it.size }) {
            var best: Cl? = null; var bs = 0.50f
            for (c in cls) { if (r.file in c.files) continue; val s = dot(c.cen, r.feature); if (s >= bs) { bs = s; best = c } }
            if (best == null) cls.add(Cl(r.feature.copyOf(), r.feature, hashSetOf(r.file), r.rowid, 1))
            else {
                for (k in best.sum.indices) best.sum[k] += r.feature[k]
                val len = Math.sqrt(best.sum.sumOf { (it * it).toDouble() }).toFloat().coerceAtLeast(1e-8f)
                best.cen = FloatArray(best.sum.size) { best.sum[it] / len }
                best.files.add(r.file); best.n++
            }
        }
        return cls.filter { it.files.size >= 2 }.sortedByDescending { it.files.size }.take(150)
            .map { Person(it.files.toList(), it.cen, it.cover, it.n) }
    }

    private fun pack(v: FloatArray): ByteArray { val b = ByteBuffer.allocate(v.size * 4); v.forEach { b.putFloat(it) }; return b.array() }
    private fun unpack(b: ByteArray): FloatArray { val bb = ByteBuffer.wrap(b); return FloatArray(b.size / 4) { bb.getFloat() } }
}
