package app.findmine

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.BitmapFactory
import java.nio.ByteBuffer

class Hit(val id: String, val name: String, val score: Float)
class FaceRow(val rowid: Long, val file: String, val feature: FloatArray, val size: Float)
class Trip(val id: Long, val title: String, val startMs: Long?, val endMs: Long?, val notes: String)

class Person(val files: List<String>, val centroid: FloatArray, val coverRow: Long, val faces: Int)

/** One small database per source: a thumbnail per photo and a face fingerprint (plus a tiny face picture) per face. Photos are not kept. */
class Store(ctx: Context, folderId: String) :
    SQLiteOpenHelper(ctx, "folder_$folderId.db", null, 8) {
    override fun onCreate(db: SQLiteDatabase) {
        // exact = 1 when ratio was read from the original photo, 0 when it came from the thumbnail (refreshed in the background)
        db.execSQL("CREATE TABLE file(id TEXT PRIMARY KEY, name TEXT, thumb BLOB, ratio REAL, exact INTEGER DEFAULT 0, size_bytes INTEGER, date_ms INTEGER, width INTEGER, height INTEGER, folder TEXT, mime TEXT, media_type TEXT DEFAULT 'photo', duration_ms INTEGER, fps REAL, has_audio INTEGER)")
        db.execSQL("CREATE TABLE face(file TEXT, feature BLOB, size REAL, front INTEGER, crop BLOB)")
        db.execSQL("CREATE INDEX face_file ON face(file)")
        db.execSQL("CREATE TABLE person_name(name TEXT, feature BLOB)")
        createV6Tables(db)
        createV7Tables(db)
        createV8Tables(db)
    }

    /** v8: subtitle lines imported for a video. Additive only. */
    private fun createV8Tables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS transcript(file TEXT NOT NULL, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL, text TEXT NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS transcript_file ON transcript(file)")
    }

    private fun createV6Tables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS favorite(file TEXT PRIMARY KEY, added_at INTEGER)")
        db.execSQL("CREATE TABLE IF NOT EXISTS collection(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT UNIQUE, created_at INTEGER)")
        db.execSQL("CREATE TABLE IF NOT EXISTS collection_item(collection_id INTEGER, file TEXT, added_at INTEGER, PRIMARY KEY(collection_id, file))")
        db.execSQL("CREATE TABLE IF NOT EXISTS activity_log(file TEXT, kind TEXT, ts INTEGER, PRIMARY KEY(file, kind))")
        db.execSQL("CREATE TABLE IF NOT EXISTS filter_preset(name TEXT PRIMARY KEY, config TEXT)")
    }

    /** v7: tags, moments, trips, per-file analysis state and timed face observations. Additive only: nothing older is touched. */
    private fun createV7Tables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS media_tag(file TEXT NOT NULL, kind TEXT NOT NULL, name TEXT NOT NULL COLLATE NOCASE, start_ms INTEGER NOT NULL DEFAULT -1, end_ms INTEGER NOT NULL DEFAULT -1, state TEXT NOT NULL DEFAULT 'confirmed', origin TEXT NOT NULL DEFAULT 'manual', model TEXT, rev TEXT, ts INTEGER, PRIMARY KEY(file, kind, name, start_ms, end_ms))")
        db.execSQL("CREATE INDEX IF NOT EXISTS media_tag_file ON media_tag(file)")
        db.execSQL("CREATE TABLE IF NOT EXISTS moment(id INTEGER PRIMARY KEY AUTOINCREMENT, file TEXT NOT NULL, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL, label TEXT, origin TEXT NOT NULL DEFAULT 'manual', ts INTEGER)")
        db.execSQL("CREATE INDEX IF NOT EXISTS moment_file ON moment(file)")
        db.execSQL("CREATE TABLE IF NOT EXISTS trip(id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, start_ms INTEGER, end_ms INTEGER, notes TEXT, created_at INTEGER)")
        db.execSQL("CREATE TABLE IF NOT EXISTS analysis_state(file TEXT NOT NULL, stage TEXT NOT NULL, rev TEXT, status TEXT, ts INTEGER, PRIMARY KEY(file, stage))")
        db.execSQL("CREATE TABLE IF NOT EXISTS face_obs(file TEXT NOT NULL, t_ms INTEGER NOT NULL, mouth REAL, front INTEGER, model TEXT, rev TEXT)")
        db.execSQL("CREATE INDEX IF NOT EXISTS face_obs_file ON face_obs(file)")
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
        if (o < 7) {   // one transaction: either all new tables exist or none do, so a killed upgrade simply runs again
            db.beginTransaction()
            try { createV7Tables(db); db.setTransactionSuccessful() } finally { db.endTransaction() }
        }
        if (o < 8) {
            db.beginTransaction()
            try { createV8Tables(db); db.setTransactionSuccessful() } finally { db.endTransaction() }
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
            "SELECT f.id, f.name, f.duration_ms FROM file f WHERE f.media_type='video' AND f.id LIKE 'content://%' AND NOT EXISTS (SELECT 1 FROM face fa WHERE fa.file=f.id) AND NOT EXISTS (SELECT 1 FROM analysis_state a WHERE a.file=f.id AND a.stage='faces' AND a.rev=COALESCE(f.size_bytes,0)||':'||COALESCE(f.date_ms,0))",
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
        try { for (id in gone) { db.delete("file", "id=?", arrayOf(id)); db.delete("face", "file=?", arrayOf(id)); dropAnalysis(db, id) }; db.setTransactionSuccessful() } finally { db.endTransaction() }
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
                dropAnalysis(db, id)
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

    // ---- v7: tags, moments, trips, analysis ----------------------------------------------------------------

    private fun dropAnalysis(db: SQLiteDatabase, id: String) {
        db.delete("media_tag", "file=?", arrayOf(id)); db.delete("moment", "file=?", arrayOf(id))
        db.delete("analysis_state", "file=?", arrayOf(id)); db.delete("face_obs", "file=?", arrayOf(id))
        db.delete("transcript", "file=?", arrayOf(id))
    }

    // ---- v8: imported transcripts --------------------------------------------------------------------------

    /** Replaces the whole transcript of a video in one transaction, so a failed import leaves the old one in place. */
    @Synchronized fun replaceTranscript(file: String, cues: List<Cue>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("transcript", "file=?", arrayOf(file))
            val ins = db.compileStatement("INSERT INTO transcript(file,start_ms,end_ms,text) VALUES(?,?,?,?)")
            for (c in cues) { ins.clearBindings(); ins.bindString(1, file); ins.bindLong(2, c.startMs); ins.bindLong(3, c.endMs); ins.bindString(4, c.text); ins.executeInsert() }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    @Synchronized fun transcriptOf(file: String): List<Cue> =
        readableDatabase.rawQuery("SELECT start_ms,end_ms,text FROM transcript WHERE file=? ORDER BY start_ms", arrayOf(file)).use { c ->
            val l = ArrayList<Cue>(); while (c.moveToNext()) l.add(Cue(c.getLong(0), c.getLong(1), c.getString(2))); l }

    @Synchronized fun deleteTranscript(file: String) { writableDatabase.delete("transcript", "file=?", arrayOf(file)) }

    /**
     * Videos that have a line holding every one of these words. SQLite folds case for plain letters only (shortcut: accented
     * capitals match exactly; Hindi has no case, so it is not affected).
     */
    @Synchronized fun filesWithTranscriptWords(words: List<String>): Set<String> {
        if (words.isEmpty()) return emptySet()
        val where = words.joinToString(" AND ") { "text LIKE ? ESCAPE '\\'" }
        return readableDatabase.rawQuery("SELECT DISTINCT file FROM transcript WHERE $where", words.map { "%" + TranscriptSearch.likeEscape(it) + "%" }.toTypedArray()).use { c ->
            val s = HashSet<String>(); while (c.moveToNext()) s.add(c.getString(0)); s }
    }

    /** Size and date of a file as one string: when it changes, analysis recorded under the old string is stale. */
    @Synchronized fun revisionOf(id: String): String =
        readableDatabase.rawQuery("SELECT COALESCE(size_bytes,0)||':'||COALESCE(date_ms,0) FROM file WHERE id=?", arrayOf(id)).use { if (it.moveToFirst()) it.getString(0) else "0:0" }

    /**
     * Adds a tag. A user tag replaces whatever was there (suggestion or rejection). A model suggestion never overwrites
     * anything, so a confirmed tag stays confirmed and a rejected one stays rejected through rescans.
     */
    @Synchronized fun addTag(file: String, kind: TagKind, name: String, startMs: Long = WHOLE_CLIP, endMs: Long = WHOLE_CLIP,
                             state: String = TagState.CONFIRMED, origin: String = "manual", model: String? = null, rev: String? = null) {
        val clean = TagLogic.clean(name) ?: return
        val cv = ContentValues().apply {
            put("file", file); put("kind", kind.name); put("name", clean); put("start_ms", startMs); put("end_ms", endMs)
            put("state", state); put("origin", origin); put("ts", System.currentTimeMillis())
            if (model != null) put("model", model); if (rev != null) put("rev", rev)
        }
        writableDatabase.insertWithOnConflict("media_tag", null, cv, if (origin == "manual") SQLiteDatabase.CONFLICT_REPLACE else SQLiteDatabase.CONFLICT_IGNORE)
    }

    @Synchronized fun removeTag(file: String, kind: TagKind, name: String, startMs: Long = WHOLE_CLIP, endMs: Long = WHOLE_CLIP) {
        writableDatabase.delete("media_tag", "file=? AND kind=? AND name=? AND start_ms=? AND end_ms=?", arrayOf(file, kind.name, name, startMs.toString(), endMs.toString()))
    }

    /** Accept or reject a suggestion. Rejected rows stay so the same suggestion is not made again. */
    @Synchronized fun setTagState(file: String, kind: TagKind, name: String, startMs: Long, endMs: Long, state: String) {
        writableDatabase.execSQL("UPDATE media_tag SET state=?, origin=CASE WHEN ?='confirmed' THEN 'model-confirmed' ELSE origin END, ts=? WHERE file=? AND kind=? AND name=? AND start_ms=? AND end_ms=?",
            arrayOf<Any>(state, state, System.currentTimeMillis(), file, kind.name, name, startMs, endMs))
    }

    /** Removes every model suggestion (confirmed and rejected rows are the user's and stay). */
    @Synchronized fun clearSuggestions(): Int = writableDatabase.delete("media_tag", "state=?", arrayOf(TagState.SUGGESTED))

    private fun readTags(c: android.database.Cursor): MediaTag = MediaTag(
        c.getString(0), TagKind.entries.firstOrNull { it.name == c.getString(1) } ?: TagKind.CUSTOM, c.getString(2),
        c.getLong(3), c.getLong(4), c.getString(5), c.getString(6))

    @Synchronized fun tagsOf(file: String): List<MediaTag> =
        readableDatabase.rawQuery("SELECT file,kind,name,start_ms,end_ms,state,origin FROM media_tag WHERE file=? AND state<>'rejected' ORDER BY kind,name", arrayOf(file)).use { c ->
            val l = ArrayList<MediaTag>(); while (c.moveToNext()) l.add(readTags(c)); l }

    /** Every non-rejected tag grouped by file. One query, used by filters, counts and exports. */
    @Synchronized fun allTags(): Map<String, List<MediaTag>> =
        readableDatabase.rawQuery("SELECT file,kind,name,start_ms,end_ms,state,origin FROM media_tag WHERE state<>'rejected'", null).use { c ->
            val m = HashMap<String, MutableList<MediaTag>>()
            while (c.moveToNext()) { val t = readTags(c); m.getOrPut(t.file) { ArrayList() }.add(t) }
            m
        }

    @Synchronized fun suggestionCount(): Int =
        readableDatabase.rawQuery("SELECT count(*) FROM media_tag WHERE state='suggested'", null).use { it.moveToFirst(); it.getInt(0) }

    @Synchronized fun addMoment(file: String, startMs: Long, endMs: Long, label: String, origin: String = "manual"): Long {
        if (endMs - startMs < 500L) return -1L
        return writableDatabase.insert("moment", null, ContentValues().apply {
            put("file", file); put("start_ms", startMs); put("end_ms", endMs); put("label", label.trim()); put("origin", origin); put("ts", System.currentTimeMillis())
        })
    }

    @Synchronized fun deleteMoment(id: Long) { writableDatabase.delete("moment", "id=?", arrayOf(id.toString())) }

    @Synchronized fun updateMoment(id: Long, startMs: Long, endMs: Long, label: String) {
        if (endMs - startMs < 500L) return
        writableDatabase.execSQL("UPDATE moment SET start_ms=?, end_ms=?, label=? WHERE id=?", arrayOf<Any>(startMs, endMs, label.trim(), id))
    }

    @Synchronized fun momentsOf(file: String): List<Moment> =
        readableDatabase.rawQuery("SELECT id,file,start_ms,end_ms,COALESCE(label,'') FROM moment WHERE file=? ORDER BY start_ms", arrayOf(file)).use { c ->
            val l = ArrayList<Moment>(); while (c.moveToNext()) l.add(Moment(c.getLong(0), c.getString(1), c.getLong(2), c.getLong(3), c.getString(4))); l }

    @Synchronized fun allMoments(): Map<String, List<Moment>> =
        readableDatabase.rawQuery("SELECT id,file,start_ms,end_ms,COALESCE(label,'') FROM moment ORDER BY start_ms", null).use { c ->
            val m = HashMap<String, MutableList<Moment>>()
            while (c.moveToNext()) { val x = Moment(c.getLong(0), c.getString(1), c.getLong(2), c.getLong(3), c.getString(4)); m.getOrPut(x.file) { ArrayList() }.add(x) }
            m
        }

    /** Files whose analysis for [stage] is recorded for their current revision. A file that changed since is not in the set. */
    @Synchronized fun analysedIds(stage: String): Set<String> =
        readableDatabase.rawQuery("SELECT a.file FROM analysis_state a JOIN file f ON f.id=a.file WHERE a.stage=? AND a.rev=COALESCE(f.size_bytes,0)||':'||COALESCE(f.date_ms,0)", arrayOf(stage)).use { c ->
            val s = HashSet<String>(); while (c.moveToNext()) s.add(c.getString(0)); s }

    /** Records that [stage] ran. status: done, noface or failed. "noface" is a result, so the file is not scanned again. */
    @Synchronized fun markAnalysed(file: String, stage: String, status: String) {
        writableDatabase.insertWithOnConflict("analysis_state", null, ContentValues().apply {
            put("file", file); put("stage", stage); put("rev", revisionOf(file)); put("status", status); put("ts", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized fun statusOf(file: String, stage: String): String? =
        readableDatabase.rawQuery("SELECT status FROM analysis_state WHERE file=? AND stage=?", arrayOf(file, stage)).use { if (it.moveToFirst()) it.getString(0) else null }

    /** Replaces the timed observations of one video. Identity (the face table) and expression cues stay in separate tables. */
    @Synchronized fun replaceObservations(file: String, obs: List<FaceObservation>, model: String) {
        val db = writableDatabase
        val rev = revisionOf(file)
        db.beginTransaction()
        try {
            db.delete("face_obs", "file=?", arrayOf(file))
            for (o in obs) db.insert("face_obs", null, ContentValues().apply {
                put("file", file); put("t_ms", o.tMs); put("mouth", o.mouthRatio); put("front", if (o.front) 1 else 0); put("model", model); put("rev", rev)
            })
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    @Synchronized fun observationsOf(file: String): List<FaceObservation> =
        readableDatabase.rawQuery("SELECT t_ms,mouth,front FROM face_obs WHERE file=? ORDER BY t_ms", arrayOf(file)).use { c ->
            val l = ArrayList<FaceObservation>(); while (c.moveToNext()) l.add(FaceObservation(c.getLong(0), c.getFloat(1), c.getInt(2) == 1)); l }

    /** Removes only the expression analysis (suggestions, observations, state) and keeps the user's own tags. */
    @Synchronized fun clearExpressionAnalysis() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("media_tag", "state=?", arrayOf(TagState.SUGGESTED))
            db.delete("face_obs", null, null)
            db.delete("analysis_state", "stage IN ('expression','moments')", null)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    /** Local videos without a detailed-moments analysis for their current revision. */
    @Synchronized fun videosWithoutMoments(): List<Triple<String, String, Long?>> =
        readableDatabase.rawQuery(
            "SELECT f.id, f.name, f.duration_ms FROM file f WHERE f.media_type='video' AND f.id LIKE 'content://%' AND NOT EXISTS (SELECT 1 FROM analysis_state a WHERE a.file=f.id AND a.stage='moments' AND a.rev=COALESCE(f.size_bytes,0)||':'||COALESCE(f.date_ms,0))",
            null
        ).use { c ->
            val l = ArrayList<Triple<String, String, Long?>>()
            while (c.moveToNext()) l.add(Triple(c.getString(0), c.getString(1) ?: "video", if (c.isNull(2)) null else c.getLong(2)))
            l
        }

    /** Drops this file's pending model suggestions before a new analysis; confirmed and rejected rows stay. */
    @Synchronized fun clearSuggestionsFor(file: String) { writableDatabase.delete("media_tag", "file=? AND state=?", arrayOf(file, TagState.SUGGESTED)) }

    /** Smile ranges the user already decided on (confirmed or rejected). A rescan must not suggest them again. */
    @Synchronized fun smileRangesBlocked(file: String): List<LongRange> =
        readableDatabase.rawQuery("SELECT start_ms,end_ms FROM media_tag WHERE file=? AND kind='EXPRESSION' AND name='Smiling' AND state<>'suggested' AND start_ms>=0", arrayOf(file)).use { c ->
            val l = ArrayList<LongRange>(); while (c.moveToNext()) l.add(c.getLong(0)..c.getLong(1)); l }

    /** Model suggestions waiting for review. */
    @Synchronized fun suggestions(): List<MediaTag> =
        readableDatabase.rawQuery("SELECT file,kind,name,start_ms,end_ms,state,origin FROM media_tag WHERE state='suggested' ORDER BY file,start_ms", null).use { c ->
            val l = ArrayList<MediaTag>(); while (c.moveToNext()) l.add(readTags(c)); l }

    @Synchronized fun addTrip(title: String, startMs: Long?, endMs: Long?, notes: String): Long {
        val t = title.trim().take(80); if (t.isEmpty()) return -1L
        return writableDatabase.insert("trip", null, ContentValues().apply {
            put("title", t); if (startMs != null) put("start_ms", startMs); if (endMs != null) put("end_ms", endMs)
            put("notes", notes.trim().take(500)); put("created_at", System.currentTimeMillis())
        })
    }

    @Synchronized fun deleteTrip(id: Long) { writableDatabase.delete("trip", "id=?", arrayOf(id.toString())) }

    @Synchronized fun trips(): List<Trip> =
        readableDatabase.rawQuery("SELECT id,title,start_ms,end_ms,COALESCE(notes,'') FROM trip ORDER BY COALESCE(start_ms,created_at) DESC", null).use { c ->
            val l = ArrayList<Trip>()
            while (c.moveToNext()) l.add(Trip(c.getLong(0), c.getString(1), if (c.isNull(2)) null else c.getLong(2), if (c.isNull(3)) null else c.getLong(3), c.getString(4)))
            l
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
            db.delete("media_tag", null, null)
            db.delete("moment", null, null)
            db.delete("analysis_state", null, null)
            db.delete("face_obs", null, null)
            db.delete("transcript", null, null)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
}
