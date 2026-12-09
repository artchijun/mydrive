package kr.artchijun.myphoto

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.BitmapFactory
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 자동 분류: 서버(공유 공간) 사진을 종류로 나눠 휴대폰에 적어 둠 (tags.db). 서버의 파일·앨범은 건드리지 않음.
 *   분석: 새것부터 한 쪽씩 목록을 읽어, 아직 안 본 사진만
 *         이름·폴더로 알면 바로, 아니면 작은 썸네일(240)을 받아 휴대폰 안의 그림 인식(ML Kit)으로 꼬리표 → 종류 (Classify)
 *   사진은 휴대폰 밖 어디로도 보내지 않음 (썸네일은 내 시놀로지에서 받고, 인식은 휴대폰 안에서)
 *   이어서 하기: 본 사진은 건너뜀. 한 번 끝까지 본 뒤에는 새 사진이 있는 앞쪽만 보고 끝냄
 */
object Tags {
    /** 규칙·모델이 바뀌면 올림 → 꼬리표가 있는 것은 규칙만 다시 적용 */
    private const val RULES = 1

    private class Db(ctx: Context) : SQLiteOpenHelper(ctx, "tags.db", null, 1) {
        override fun onCreate(d: SQLiteDatabase) {
            d.execSQL("CREATE TABLE t(id INTEGER PRIMARY KEY, name TEXT, size INTEGER, time INTEGER, type TEXT, folder INTEGER, ck TEXT, unit INTEGER, w INTEGER, h INTEGER, orient INTEGER, dur INTEGER, kind TEXT, labels TEXT, rules INTEGER)")
            d.execSQL("CREATE INDEX t_kind ON t(kind, time DESC)")
        }
        override fun onUpgrade(d: SQLiteDatabase, a: Int, b: Int) {}
    }
    @Volatile private var dbh: Db? = null
    private fun db(ctx: Context) = (dbh ?: synchronized(this) { dbh ?: Db(ctx.applicationContext).also { dbh = it } }).writableDatabase

    // ---------- 읽기 (화면) ----------
    /** 종류마다: 장수와 가장 새 사진(표지). 없는 종류는 빠짐. Classify.kinds 순서 */
    fun groups(ctx: Context): List<Group> {
        val got = HashMap<String, Group>()
        db(ctx).rawQuery("SELECT kind, COUNT(*), unit, ck, MAX(time) FROM t GROUP BY kind", null).use { c ->
            while (c.moveToNext()) { val k = c.getString(0); got[k] = Group(Classify.kinds.indexOfFirst { it.id == k }.toLong(), Classify.name(k), c.getInt(1), c.getLong(2), c.getString(3) ?: "") }
        }
        return Classify.kinds.mapNotNull { got[it.id] }
    }

    /** 그 종류의 사진 (찍은 때 새것부터) */
    fun items(ctx: Context, kind: String, offset: Int, limit: Int): List<Item> {
        val out = ArrayList<Item>()
        db(ctx).rawQuery("SELECT id,name,size,time,type,folder,ck,unit,w,h,orient,dur FROM t WHERE kind=? ORDER BY time DESC, id DESC LIMIT ? OFFSET ?", arrayOf(kind, limit.toString(), offset.toString())).use { c ->
            while (c.moveToNext()) out += Item(c.getLong(0), c.getString(1), c.getLong(2), c.getLong(3), c.getString(4), c.getLong(5), c.getString(6) ?: "", c.getLong(7), c.getInt(8), c.getInt(9), c.getInt(10), false, dur = c.getLong(11))
        }
        return out
    }

    fun count(ctx: Context): Int = db(ctx).rawQuery("SELECT COUNT(*) FROM t", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    /** 서버에서 지운 사진은 분류에서도 뺌 */
    fun remove(ctx: Context, ids: Collection<Long>) { val d = db(ctx); for (part in ids.chunked(500)) d.execSQL("DELETE FROM t WHERE id IN (${part.joinToString(",")})") }
    /** 종류 바꾸기 (잘못 나뉜 것을 손으로 고침 — 다시 분석해도 유지되게 꼬리표에 표시) */
    fun setKind(ctx: Context, ids: Collection<Long>, kind: String) {
        val d = db(ctx); for (part in ids.chunked(500)) d.execSQL("UPDATE t SET kind=?, labels='!' WHERE id IN (${part.joinToString(",")})", arrayOf(kind))
    }

    // ---------- 분석 ----------
    class Progress(val done: Int, val total: Int, val running: Boolean, val error: String? = null)
    @Volatile private var running = false
    @Volatile private var stop = false
    @Volatile var progress = Progress(0, 0, false); private set
    @Volatile var onProgress: ((Progress) -> Unit)? = null
    val isRunning get() = running
    fun stop() { stop = true }

    private fun say(p: Progress) { progress = p; onProgress?.invoke(p) }

    /** 분석 시작 (이미 하는 중이면 그대로). 일하는 스레드를 따로 띄움 — 앱이 켜져 있는 동안 계속 */
    fun start(ctx0: Context) {
        val ctx = ctx0.applicationContext
        synchronized(this) { if (running) return; running = true; stop = false }
        Thread({
            var err: String? = null
            val seen = AtomicInteger(count(ctx)); var total = 0
            try {
                val ph = Photos(ctx); val ns = Photos.TEAM; val pf = Prefs(ctx)
                total = try { ph.syno.call("$ns.Browse.Item", "count", 7).optInt("count") } catch (e: Exception) { 0 }
                say(Progress(seen.get(), total, true))
                relabel(ctx)
                val d = db(ctx)
                val known = HashSet<Long>()
                d.rawQuery("SELECT id FROM t", null).use { c -> while (c.moveToNext()) known += c.getLong(0) }
                val full = pf.bool("tags_full", false)   // 한 번 끝까지 봤나
                val paths = HashMap<Long, String>()
                fun path(fid: Long): String = synchronized(paths) { paths[fid] } ?: (try { ph.folder(ns, fid).path } catch (e: Exception) { "" }).also { synchronized(paths) { paths[fid] = it } }
                val labeler = ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0.5f).build())
                val pool = Executors.newFixedThreadPool(4)
                try {
                    var off = 0; var lastSay = 0L
                    while (!stop) {
                        val page = ph.list(ns, off, 500)
                        if (page.isEmpty()) { pf.putBool("tags_full", true); break }
                        off += page.size
                        val fresh = page.filter { it.id !in known }
                        if (fresh.isNotEmpty()) {
                            val rows = java.util.Collections.synchronizedList(ArrayList<Array<Any?>>())
                            val jobs = fresh.map { it0 -> pool.submit {
                                if (stop) return@submit
                                val folder = path(it0.folderId)
                                var labels = ""
                                val kind = Classify.byPath(it0.name, folder, it0.video) ?: run {
                                    // 그림 인식: 작은 썸네일로 충분 (캐시에 두지 않고 바로 읽음 — 보던 사진의 캐시를 밀어내지 않게)
                                    val bmp = if (it0.cacheKey.isEmpty() || it0.noServerThumb) null else try { ph.syno.thumbStream(ns, it0.unitId, it0.cacheKey, "sm").use { s -> BitmapFactory.decodeStream(s) } } catch (e: Exception) { null }
                                    if (bmp == null) return@submit   // 썸네일이 아직 없거나 못 받음 → 다음에 다시
                                    val got = try { Tasks.await(labeler.process(InputImage.fromBitmap(bmp, 0)), 20, TimeUnit.SECONDS).map { l -> l.text to l.confidence } } catch (e: Exception) { return@submit }
                                    bmp.recycle()
                                    labels = Classify.pack(got)
                                    Classify.byLabels(got)
                                }
                                rows += arrayOf(it0.id, it0.name, it0.size, it0.time, it0.type, it0.folderId, it0.cacheKey, it0.unitId, it0.w, it0.h, it0.orient, it0.dur, kind, labels, RULES)
                                val n = seen.incrementAndGet(); val now = System.currentTimeMillis()
                                if (now - lastSay > 700) { lastSay = now; say(Progress(n, maxOf(total, n), true)) }
                            } }
                            jobs.forEach { try { it.get() } catch (e: Exception) {} }
                            d.beginTransaction()
                            try { for (r in rows) d.execSQL("INSERT OR REPLACE INTO t(id,name,size,time,type,folder,ck,unit,w,h,orient,dur,kind,labels,rules) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", r); d.setTransactionSuccessful() } finally { d.endTransaction() }
                            rows.forEach { known += it[0] as Long }
                        } else if (full) break   // 끝까지 본 적이 있고 이 쪽에 새것이 없으면 그 뒤도 없음
                        if (page.size < 500) { if (!stop) pf.putBool("tags_full", true); break }
                    }
                } finally { pool.shutdownNow(); labeler.close() }
            } catch (e: Throwable) { err = e.message ?: e.javaClass.simpleName }   // 그림 인식 엔진을 못 쓰는 기기여도 앱은 멀쩡하게 (오류는 화면에 적음)
            running = false
            val n = count(ctx)
            say(Progress(n, maxOf(total, n), false, err))
        }, "tags").apply { priority = Thread.MIN_PRIORITY + 1 }.start()
    }

    /** 규칙이 바뀌었으면: 적어 둔 꼬리표로 종류만 다시 (손으로 고친 것 '!…' 은 그대로) */
    private fun relabel(ctx: Context) {
        val d = db(ctx); val fix = ArrayList<Pair<Long, String>>()
        d.rawQuery("SELECT id, labels FROM t WHERE rules<? AND labels<>'' AND labels NOT LIKE '!%'", arrayOf(RULES.toString())).use { c ->
            while (c.moveToNext()) fix += c.getLong(0) to Classify.byLabels(Classify.unpack(c.getString(1)))
        }
        d.beginTransaction()
        try { for ((id, k) in fix) d.execSQL("UPDATE t SET kind=?, rules=? WHERE id=?", arrayOf<Any>(k, RULES, id)); d.execSQL("UPDATE t SET rules=$RULES WHERE rules<$RULES"); d.setTransactionSuccessful() } finally { d.endTransaction() }
    }
}
