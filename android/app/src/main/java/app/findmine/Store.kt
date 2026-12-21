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
    SQLiteOpenHelper(ctx, "folder_$folderId.db", null, 6) {
    override fun onCreate(db: SQLiteDatabase) {
        // exact = 1 when ratio was read from the original photo, 0 when it came from the thumbnail (refreshed in the background)
        db.execSQL("CREATE TABLE file(id TEXT PRIMARY KEY, name TEXT, thumb BLOB, ratio REAL, exact INTEGER DEFAULT 0, size_bytes INTEGER, date_ms INTEGER, width INTEGER, height INTEGER, folder TEXT, mime TEXT, media_type TEXT DEFAULT 'photo', duration_ms INTEGER, fps REAL, has_audio INTEGER)")
        db.execSQL("CREATE TABLE face(file TEXT, feature BLOB, size REAL, front INTEGER, crop BLOB)")
        db.execSQL("CREATE INDEX face_file ON face(file)")
        db.execSQL("CREATE TABLE person_name(name TEXT, feature BLOB)")
        createV6Tables(db)
    }

    private fun createV6Tables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS favorite(file TEXT PRIMARY KEY, added_at INTEGER)")
        db.execSQL("CREATE TABLE IF NOT EXISTS collection(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT UNIQUE, created_at INTEGER)")
        db.execSQL("CREATE TABLE IF NOT EXISTS collection_item(collection_id INTEGER, file TEXT, added_at INTEGER, PRIMARY KEY(collection_id, file))")
        db.execSQL("CREATE TABLE IF NOT EXISTS activity_log(file TEXT, kind TEXT, ts INTEGER, PRIMARY KEY(file, kind))")
        db.execSQL("CREATE TABLE IF NOT EXISTS filter_preset(name TEXT PRIMARY KEY, config TEXT)")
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
        if (o < 6) {
            db.beginTransaction()
            try {
                for (col in listOf(
                    "size_bytes INTEGER", "date_ms INTEGER", "width INTEGER", "height INTEGER",
                    "folder TEXT", "mime TEXT", "media_type TEXT DEFAULT 'photo'",
                    "duration_ms INTEGER", "fps REAL", "has_audio INTEGER"
                )) {
                    runCatching { db.execSQL("ALTER TABLE file ADD COLUMN $col") }
                }
                createV6Tables(db)
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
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

    /** Replaces detected faces for one existing file without touching its thumbnail or metadata. */
    @Synchronized fun replaceFaces(fileId: String, faces: List<Face>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("face", "file=?", arrayOf(fileId))
            for (f in faces) {
                db.insert("face", null, ContentValues().apply {
                    put("file", fileId); put("feature", pack(f.feature)); put("size", f.size)
                    put("front", if (f.front) 1 else 0)
                    f.crop?.let { put("crop", it) }
                })
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    /** Local video records that currently have zero indexed face rows (for optional periodic face scanning). */
    @Synchronized fun videosWithoutFaces(): List<Triple<String, String, Long?>> =
        readableDatabase.rawQuery(
            "SELECT f.id, f.name, f.duration_ms FROM file f WHERE f.media_type='video' AND f.id LIKE 'content://%' AND NOT EXISTS (SELECT 1 FROM face fa WHERE fa.file=f.id)",
            null
        ).use { c ->
            val l = ArrayList<Triple<String, String, Long?>>()
            while (c.moveToNext()) l.add(Triple(c.getString(0), c.getString(1) ?: "video", if (c.isNull(2)) null else c.getLong(2)))
            l
        }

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

    @Synchronized fun videoCount(): Int =
        readableDatabase.rawQuery("SELECT count(*) FROM file WHERE media_type='video'", null).use { it.moveToFirst(); it.getInt(0) }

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

    /** Forgets only items of the specified media_type ('photo' or 'video') missing from `keep`. Protects media when one permission is denied. */
    @Synchronized fun pruneByType(keep: Set<String>, mediaType: String): Int {
        val db = writableDatabase
        val gone = db.rawQuery(
            "SELECT id FROM file WHERE COALESCE(media_type,'photo')=?",
            arrayOf(mediaType)
        ).use { c ->
            val l = ArrayList<String>()
            while (c.moveToNext()) if (c.getString(0) !in keep) l.add(c.getString(0))
            l
        }
        if (gone.isEmpty()) return 0
        db.beginTransaction()
        try {
            for (id in gone) {
                db.delete("file", "id=?", arrayOf(id))
                db.delete("face", "file=?", arrayOf(id))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return gone.size
    }

    /** Local items missing size, date, dimensions, folder, or MIME (for seamless upgrade backfill). */
    @Synchronized fun missingMeta(): List<Pair<String, String>> =
        readableDatabase.rawQuery(
            "SELECT id,name FROM file WHERE id LIKE 'content://%' AND (size_bytes IS NULL OR date_ms IS NULL OR width IS NULL OR height IS NULL OR folder IS NULL OR mime IS NULL)",
            null
        ).use { c ->
            val l = ArrayList<Pair<String, String>>()
            while (c.moveToNext()) l.add(c.getString(0) to (c.getString(1) ?: ""))
            l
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

    // ---- Phase 2 & 3: metadata, favourites, collections, activity, presets ----

    @Synchronized fun allMeta(): Map<String, ItemMeta> =
        readableDatabase.rawQuery(
            "SELECT id,name,ratio,size_bytes,date_ms,width,height,folder,mime,media_type,duration_ms,fps,has_audio FROM file",
            null
        ).use { c ->
            val map = HashMap<String, ItemMeta>(c.count * 2)
            while (c.moveToNext()) {
                val id = c.getString(0)
                map[id] = ItemMeta(
                    id = id,
                    name = c.getString(1) ?: id,
                    ratio = if (c.isNull(2)) null else c.getFloat(2),
                    sizeBytes = if (c.isNull(3)) null else c.getLong(3),
                    dateMs = if (c.isNull(4)) null else c.getLong(4),
                    width = if (c.isNull(5)) null else c.getInt(5),
                    height = if (c.isNull(6)) null else c.getInt(6),
                    folder = if (c.isNull(7)) null else c.getString(7),
                    mime = if (c.isNull(8)) null else c.getString(8),
                    mediaType = if (c.isNull(9)) "photo" else c.getString(9),
                    durationMs = if (c.isNull(10)) null else c.getLong(10),
                    fps = if (c.isNull(11)) null else c.getFloat(11),
                    hasAudio = if (c.isNull(12)) null else c.getInt(12) == 1
                )
            }
            map
        }

    @Synchronized fun updateMeta(items: List<ItemMeta>) {
        if (items.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (m in items) {
                val cv = ContentValues().apply {
                    m.sizeBytes?.let { put("size_bytes", it) }
                    m.dateMs?.let { put("date_ms", it) }
                    m.width?.let { put("width", it) }
                    m.height?.let { put("height", it) }
                    m.folder?.let { put("folder", it) }
                    m.mime?.let { put("mime", it) }
                    put("media_type", m.mediaType)
                    m.durationMs?.let { put("duration_ms", it) }
                    m.fps?.let { put("fps", it) }
                    m.hasAudio?.let { put("has_audio", if (it) 1 else 0) }
                    m.ratio?.let { put("ratio", it); put("exact", 1) }
                }
                db.update("file", cv, "id=?", arrayOf(m.id))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    @Synchronized fun isFavorite(id: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM favorite WHERE file=?", arrayOf(id)).use { it.moveToFirst() }

    @Synchronized fun favoriteIds(): Set<String> =
        readableDatabase.rawQuery("SELECT file FROM favorite", null).use { c ->
            val s = HashSet<String>(); while (c.moveToNext()) s.add(c.getString(0)); s
        }

    @Synchronized fun toggleFavorite(id: String): Boolean {
        val db = writableDatabase
        return if (isFavorite(id)) {
            db.delete("favorite", "file=?", arrayOf(id))
            false
        } else {
            db.insertWithOnConflict("favorite", null, ContentValues().apply {
                put("file", id); put("added_at", System.currentTimeMillis())
            }, SQLiteDatabase.CONFLICT_REPLACE)
            true
        }
    }

    @Synchronized fun favorites(): List<Hit> =
        readableDatabase.rawQuery(
            "SELECT f.id,f.name FROM favorite fav JOIN file f ON f.id=fav.file ORDER BY fav.added_at DESC",
            null
        ).use { c ->
            val l = ArrayList<Hit>(); while (c.moveToNext()) l.add(Hit(c.getString(0), c.getString(1), 0f)); l
        }

    @Synchronized fun collections(): List<NamedCollection> =
        readableDatabase.rawQuery(
            "SELECT c.id,c.name,COUNT(ci.file) FROM collection c LEFT JOIN collection_item ci ON c.id=ci.collection_id GROUP BY c.id ORDER BY c.name COLLATE NOCASE",
            null
        ).use { c ->
            val l = ArrayList<NamedCollection>()
            while (c.moveToNext()) l.add(NamedCollection(c.getLong(0), c.getString(1), c.getInt(2)))
            l
        }

    @Synchronized fun createCollection(name: String): Long? {
        val trimmed = name.trim()
        if (trimmed.isBlank()) return null
        return runCatching {
            writableDatabase.insertOrThrow("collection", null, ContentValues().apply {
                put("name", trimmed); put("created_at", System.currentTimeMillis())
            })
        }.getOrNull()
    }

    @Synchronized fun deleteCollection(id: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("collection_item", "collection_id=?", arrayOf(id.toString()))
            db.delete("collection", "id=?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    @Synchronized fun addToCollection(collectionId: Long, fileIds: Collection<String>) {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            for (fid in fileIds) {
                db.insertWithOnConflict("collection_item", null, ContentValues().apply {
                    put("collection_id", collectionId); put("file", fid); put("added_at", now)
                }, SQLiteDatabase.CONFLICT_IGNORE)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    @Synchronized fun collectionItems(collectionId: Long): List<Hit> =
        readableDatabase.rawQuery(
            "SELECT f.id,f.name FROM collection_item ci JOIN file f ON f.id=ci.file WHERE ci.collection_id=? ORDER BY ci.added_at DESC",
            arrayOf(collectionId.toString())
        ).use { c ->
            val l = ArrayList<Hit>(); while (c.moveToNext()) l.add(Hit(c.getString(0), c.getString(1), 0f)); l
        }

    @Synchronized fun recordActivity(fileId: String, kind: String) {
        writableDatabase.insertWithOnConflict("activity_log", null, ContentValues().apply {
            put("file", fileId); put("kind", kind); put("ts", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized fun recentActivity(kind: String, limit: Int = 30): List<Hit> =
        readableDatabase.rawQuery(
            "SELECT f.id,f.name FROM activity_log a JOIN file f ON f.id=a.file WHERE a.kind=? ORDER BY a.ts DESC LIMIT ?",
            arrayOf(kind, limit.toString())
        ).use { c ->
            val l = ArrayList<Hit>(); while (c.moveToNext()) l.add(Hit(c.getString(0), c.getString(1), 0f)); l
        }

    @Synchronized fun clearActivity(kind: String) {
        writableDatabase.delete("activity_log", "kind=?", arrayOf(kind))
    }

    @Synchronized fun savePreset(name: String, configJson: String) {
        if (name.isBlank()) return
        writableDatabase.insertWithOnConflict("filter_preset", null, ContentValues().apply {
            put("name", name.trim()); put("config", configJson)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized fun presets(): Map<String, String> =
        readableDatabase.rawQuery("SELECT name,config FROM filter_preset ORDER BY name COLLATE NOCASE", null).use { c ->
            val m = LinkedHashMap<String, String>()
            while (c.moveToNext()) m[c.getString(0)] = c.getString(1)
            m
        }

    @Synchronized fun deletePreset(name: String) {
        writableDatabase.delete("filter_preset", "name=?", arrayOf(name))
    }

    /** Clears locally cached thumbnails, face vectors, and activity logs for privacy when requested by the user. */
    @Synchronized fun clearCachedMediaData() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("face", null, null)
            db.delete("file", null, null)
            db.delete("favorite", null, null)
            db.delete("collection_item", null, null)
            db.delete("activity_log", null, null)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
}
