package kr.artchijun.myphoto

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.provider.MediaStore
import java.util.TimeZone

/**
 * 휴대폰 ↔ 서버 대조.
 *   서버 목록 (가벼운 정보만, library.db): 백업 폴더(올릴 곳 기기 폴더 아래)만 읽은 것 — 빠름, 기본
 *                                         서버 전체(공유 공간 모든 사진)를 읽은 것 — 넓혀 볼 때 (12만 장에 30초쯤)
 *   휴대폰 목록: MediaStore 의 모든 사진·동영상 (어느 폴더든)
 *   같은 것 찾기: ① 이름(대소문자 무시)·크기가 같음  ② 이름은 달라도 크기가 같고 찍은 때가 몇 초 안쪽 (시간대 차이로 몇 시간 어긋난 것 포함)
 *   상태: 백업됨(둘 다 있음) · 서버에만 · 휴대폰에만(백업 안 됨)
 */
object Library {
    const val BOTH = 1; const val SERVER_ONLY = 2; const val PHONE_ONLY = 3

    /** 휴대폰의 사진·동영상 하나 */
    class Phone(val key: Long, val video: Boolean, val rel: String, val name: String, val size: Long, val taken: Long) {
        val uri: Uri get() = ContentUris.withAppendedId(if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, key / 2)
        /** 시놀로지의 time 과 같은 꼴 (그 곳 시각을 UTC 로 적은 초) */
        val srvTime: Long get() = (taken + TimeZone.getDefault().getOffset(taken)) / 1000
        /** 격자·뷰어에서 쓰는 모양 (id 는 서버 번호와 겹치지 않게 음수) */
        fun toItem() = Item(-key, name, size, srvTime, if (video) "video" else "photo", 0, "", 0, 0, 0, 1, false, local = uri.toString())
    }
    class Match(val server: Item, val how: String)   // how: "이름·크기" · "크기·찍은 때"

    /** 대조 범위: 백업 폴더(올릴 곳 = 기기 폴더 아래)만 · 서버 전체 */
    const val BACKUP = 1; const val ALL = 0
    private fun table(scope: Int) = if (scope == BACKUP) "srvb" else "srv"
    private fun key(scope: Int, k: String) = (if (scope == BACKUP) "libb_" else "lib_") + k

    private class Db(ctx: Context) : SQLiteOpenHelper(ctx, "library.db", null, 2) {
        override fun onCreate(d: SQLiteDatabase) {
            d.execSQL("CREATE TABLE srv(id INTEGER PRIMARY KEY, name TEXT, size INTEGER, time INTEGER, folder INTEGER, type TEXT, ck TEXT, unit INTEGER, w INTEGER, h INTEGER)")
            d.execSQL("CREATE TABLE fold(id INTEGER PRIMARY KEY, path TEXT)")
            onUpgrade(d, 1, 2)
        }
        // 2: 백업 폴더만 읽은 목록 (srvb)
        override fun onUpgrade(d: SQLiteDatabase, a: Int, b: Int) {
            if (a < 2) d.execSQL("CREATE TABLE srvb(id INTEGER PRIMARY KEY, name TEXT, size INTEGER, time INTEGER, folder INTEGER, type TEXT, ck TEXT, unit INTEGER, w INTEGER, h INTEGER)")
        }
    }
    @Volatile private var dbh: Db? = null
    fun db(ctx: Context) = (dbh ?: synchronized(this) { dbh ?: Db(ctx.applicationContext).also { dbh = it } }).writableDatabase

    // ---------- 서버 목록 ----------
    private val busy = HashSet<Int>()   // 지금 읽는 중인 범위 (범위마다 따로 — 서버 전체를 읽는 동안에도 백업 폴더는 읽을 수 있게)
    fun isRefreshing(scope: Int) = synchronized(busy) { scope in busy }
    /** 마지막으로 서버 목록을 읽은 때 (ms) · 그때 읽은 장수 · (백업 폴더) 그때의 폴더 경로 */
    fun serverAt(ctx: Context, scope: Int = ALL) = Prefs(ctx).long(key(scope, "at"), 0)
    fun serverCount(ctx: Context, scope: Int = ALL) = Prefs(ctx).int(key(scope, "n"), 0)
    fun backupRoot(ctx: Context) = Backup.Settings(ctx).root.let { if (it.isEmpty()) "" else "/$it" }
    fun hasServer(ctx: Context, scope: Int = ALL) = serverAt(ctx, scope) > 0 && (scope == ALL || Prefs(ctx).str("libb_root", "") == backupRoot(ctx))
    /** 다시 읽어야 하나: 없거나, maxAge 보다 오래됐거나, 그 뒤에 백업으로 올린 것이 있거나, (백업 폴더) 올릴 곳이 바뀌었으면 */
    fun stale(ctx: Context, maxAge: Long, scope: Int = ALL): Boolean {
        val at = serverAt(ctx, scope)
        return !hasServer(ctx, scope) || System.currentTimeMillis() - at > maxAge || Backup.Settings(ctx).lastOk > at
    }

    /**
     * 서버 목록을 다시 읽어 적음.
     *   ALL: 공유 공간 전체 (5000장씩) — progress(읽은 장수, 전체 장수)
     *   BACKUP: 올릴 곳(기기 폴더)과 그 아래 폴더만 — progress(읽은 장수, -읽은 폴더 수)
     */
    fun refreshServer(ctx: Context, scope: Int = ALL, stop: () -> Boolean = { false }, progress: (Int, Int) -> Unit = { _, _ -> }): Boolean {
        if (!synchronized(busy) { busy.add(scope) }) return false
        try {
            val ph = Photos(ctx); val ns = Photos.TEAM
            val all = ArrayList<Item>()
            val paths = HashMap<Long, String>()
            if (scope == ALL) {
                val total = try { ph.syno.call("$ns.Browse.Item", "count", 7).optInt("count") } catch (e: Exception) { 0 }
                if (total > 0) {
                    // 장수를 알면 5000장씩 4쪽을 함께 받음 (멀리서·터널로 읽을 때 기다림이 겹쳐 훨씬 빠름)
                    val pages = (total + 4999) / 5000 + 1   // 그사이 늘었을 수 있어 한 쪽 더
                    val got = arrayOfNulls<List<Item>>(pages)
                    val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
                    val done = java.util.concurrent.atomic.AtomicInteger()
                    val err = java.util.concurrent.atomic.AtomicReference<Exception?>(null)
                    for (i in 0 until pages) pool.execute {
                        if (stop() || err.get() != null) return@execute
                        try { got[i] = ph.list(ns, i * 5000, 5000); progress(done.addAndGet(got[i]!!.size), maxOf(total, done.get())) }
                        catch (e: Exception) { err.compareAndSet(null, e) }
                    }
                    pool.shutdown(); while (!pool.awaitTermination(200, java.util.concurrent.TimeUnit.MILLISECONDS)) { if (stop()) { pool.shutdownNow(); return false } }
                    err.get()?.let { throw it }
                    if (stop()) return false
                    got.forEach { it?.let { l -> all += l } }
                    // 마지막 쪽까지 꽉 찼으면 더 있음 → 이어서
                    var off = pages * 5000
                    if (got.last()?.size == 5000) while (true) { val page = ph.list(ns, off, 5000); all += page; off += page.size; if (page.size < 5000) break }
                } else {
                    var off = 0
                    while (true) {
                        if (stop()) return false
                        val page = ph.list(ns, off, 5000)
                        all += page; off += page.size
                        progress(all.size, maxOf(total, all.size))
                        if (page.size < 5000) break
                    }
                }
            } else {
                val root = backupRoot(ctx)
                if (root.isEmpty()) throw IllegalStateException("백업 화면에서 '올릴 곳'(기기 폴더)을 먼저 정해 주세요")
                val rid = ph.folderByPath(ns, root, false) ?: throw IllegalStateException("서버에 $root 폴더가 아직 없습니다")
                // 폴더마다 (사진 목록 + 하위 폴더 목록) 을 6개씩 함께 읽음
                val pool = java.util.concurrent.Executors.newFixedThreadPool(6)
                val pendingN = java.util.concurrent.atomic.AtomicInteger(0)
                val nf = java.util.concurrent.atomic.AtomicInteger(0)
                val err = java.util.concurrent.atomic.AtomicReference<Exception?>(null)
                val lock = Any()
                fun visit(fid: Long, fpath: String) {
                    pendingN.incrementAndGet()
                    pool.execute {
                        try {
                            if (stop() || err.get() != null) return@execute
                            val mine = ArrayList<Item>()
                            var off = 0
                            while (true) {
                                val page = ph.list(ns, off, 5000, mapOf("folder_id" to fid))
                                mine += page; off += page.size
                                if (page.size < 5000) break
                            }
                            val subs = ph.folders(ns, fid)
                            synchronized(lock) { all += mine; paths[fid] = fpath; progress(all.size, -nf.incrementAndGet()) }
                            for (f in subs) visit(f.id, f.path)
                        } catch (e: Exception) { err.compareAndSet(null, e) }
                        finally { pendingN.decrementAndGet() }
                    }
                }
                visit(rid, root)
                while (pendingN.get() > 0) { if (stop()) { pool.shutdownNow(); return false }; Thread.sleep(50) }
                pool.shutdown()
                err.get()?.let { throw it }
            }
            val d = db(ctx)
            d.beginTransaction()
            try {
                val t = table(scope)
                d.execSQL("DELETE FROM $t")
                val st = d.compileStatement("INSERT OR REPLACE INTO $t(id,name,size,time,folder,type,ck,unit,w,h) VALUES(?,?,?,?,?,?,?,?,?,?)")
                for (it in all) {
                    st.clearBindings()
                    st.bindLong(1, it.id); st.bindString(2, it.name); st.bindLong(3, it.size); st.bindLong(4, it.time); st.bindLong(5, it.folderId)
                    st.bindString(6, it.type); st.bindString(7, it.cacheKey); st.bindLong(8, it.unitId); st.bindLong(9, it.w.toLong()); st.bindLong(10, it.h.toLong())
                    st.executeInsert()
                }
                for ((id, path) in paths) d.insertWithOnConflict("fold", null, ContentValues().apply { put("id", id); put("path", path) }, SQLiteDatabase.CONFLICT_REPLACE)
                d.setTransactionSuccessful()
            } finally { d.endTransaction() }
            val pf = Prefs(ctx)
            pf.putLong(key(scope, "at"), System.currentTimeMillis()); pf.putInt(key(scope, "n"), all.size)
            if (scope == BACKUP) pf.putStr("libb_root", backupRoot(ctx))
            synchronized(this) { index.remove(scope) }
            return true
        } finally { synchronized(busy) { busy.remove(scope) } }
    }

    // 서버 찾기표 (범위마다, 처음 쓸 때 DB 에서 만듦)
    /** byName: 이름 → 서버 번호들 (휴대폰에서 편집해 크기가 바뀐 사진을 원본과 짝지으려고) */
    private class Index(val byNameSize: HashMap<String, Long>, val bySize: HashMap<Long, LongArray>, val time: HashMap<Long, Long>, val byName: HashMap<String, LongArray> = HashMap())
    private val index = HashMap<Int, Index>()
    private fun idx(ctx: Context, scope: Int): Index = synchronized(this) {
        index[scope]?.let { return@synchronized it }
        val ns = HashMap<String, Long>(); val bs = HashMap<Long, ArrayList<Long>>(); val tm = HashMap<Long, Long>(); val bnm = HashMap<String, ArrayList<Long>>()
        db(ctx).rawQuery("SELECT id, name, size, time FROM ${table(scope)}", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0); val size = c.getLong(2)
                ns.putIfAbsent(c.getString(1).lowercase() + "|" + size, id)
                bnm.getOrPut(c.getString(1).lowercase()) { ArrayList(1) } += id
                bs.getOrPut(size) { ArrayList(1) } += id
                tm[id] = c.getLong(3)
            }
        }
        Index(ns, HashMap(bs.mapValues { it.value.toLongArray() }), tm, HashMap(bnm.mapValues { it.value.toLongArray() })).also { index[scope] = it }
    }

    /** 백업으로 방금 올린 것을 목록에도 적어 둠 (다음 대조에서 바로 '이미 있음'으로 — 목록을 다시 읽기 전에도) */
    fun addServer(ctx: Context, p: Phone, folderId: Long, scope: Int = BACKUP) {
        if (!hasServer(ctx, scope)) return
        val id = -1_000_000_000_000L - p.key   // 서버 번호를 모를 때: 서버 번호(양수)와 겹치지 않게
        db(ctx).insertWithOnConflict(table(scope), null, ContentValues().apply {
            put("id", id); put("name", p.name); put("size", p.size); put("time", p.srvTime); put("folder", folderId)
            put("type", if (p.video) "video" else "photo"); put("ck", ""); put("unit", 0); put("w", 0); put("h", 0)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        synchronized(this) {
            index[scope]?.let { ix ->
                ix.byNameSize.putIfAbsent(p.name.lowercase() + "|" + p.size, id)
                ix.byName[p.name.lowercase()] = (ix.byName[p.name.lowercase()] ?: LongArray(0)) + id
                ix.bySize[p.size] = (ix.bySize[p.size] ?: LongArray(0)) + id
                ix.time[id] = p.srvTime
            }
        }
    }

    /** 서버에서 사진을 다른 폴더로 옮겼음 → 적어 둔 목록의 폴더도 고침 (번호를 모르던 것은 그 폴더의 같은 이름으로) */
    fun moved(ctx: Context, id: Long, from: Long, name: String, to: Long) {
        for (t in listOf("srv", "srvb")) {
            if (id > 0) db(ctx).execSQL("UPDATE $t SET folder=$to WHERE id=$id")   // 번호로 바로 (이름으로 찾기는 표 전체를 훑어 느림 — 번호가 없을 때만)
            else db(ctx).execSQL("UPDATE $t SET folder=$to WHERE folder=$from AND id<0 AND name=?", arrayOf(name))
        }
    }
    /** 여러 장을 한 번에 (한 묶음으로 적어 빠르게) */
    fun movedAll(ctx: Context, items: List<Triple<Long, Long, String>>, to: Long) {
        val d = db(ctx); d.beginTransaction()
        try { for ((id, from, name) in items) moved(ctx, id, from, name, to); d.setTransactionSuccessful() } finally { d.endTransaction() }
    }

    // ---------- 장치(공유 공간 맨 위 폴더)별 사진 ----------
    private val devCache = HashMap<String, Pair<Long, List<Item>>>()
    /** 맨 위 폴더들 (장치) */
    fun devices(ctx: Context): List<String> = Photos(ctx).folders(Photos.TEAM, 1L).map { it.path }
    /**
     * 그 장치 폴더 아래(하위 폴더 포함) 사진·동영상, 찍은 때 새것부터. 10분 동안은 다시 읽지 않음.
     * 이 휴대폰의 백업 폴더면 백업 대조에 쓰는 목록(12시간마다 새로)을 그대로 씀.
     */
    fun deviceItems(ctx: Context, path: String, force: Boolean = false): List<Item> {
        synchronized(devCache) { devCache[path]?.let { (t, l) -> if (!force && System.currentTimeMillis() - t < 10 * 60_000L) return l } }
        val list: List<Item> = if (path == backupRoot(ctx) && hasServer(ctx, BACKUP) && !force) {
            db(ctx).rawQuery("SELECT id,name,size,time,folder,type,ck,unit,w,h FROM srvb ORDER BY time DESC", null).use { c ->
                val out = ArrayList<Item>(c.count)
                while (c.moveToNext()) out += Item(c.getLong(0), c.getString(1), c.getLong(2), c.getLong(3), c.getString(5), c.getLong(4), c.getString(6), c.getLong(7), c.getInt(8), c.getInt(9), 1, false)
                out
            }
        } else {
            val ph = Photos(ctx); val ns = Photos.TEAM
            val rid = ph.folderByPath(ns, path, false) ?: return emptyList()
            val all = java.util.Collections.synchronizedList(ArrayList<Item>())
            val pool = java.util.concurrent.Executors.newFixedThreadPool(6)
            val pending = java.util.concurrent.atomic.AtomicInteger(0)
            val err = java.util.concurrent.atomic.AtomicReference<Exception?>(null)
            fun visit(fid: Long) {
                pending.incrementAndGet()
                pool.execute {
                    try {
                        if (err.get() != null) return@execute
                        var off = 0
                        while (true) { val page = ph.list(ns, off, 5000, mapOf("folder_id" to fid)); all += page; off += page.size; if (page.size < 5000) break }
                        for (f in ph.folders(ns, fid)) visit(f.id)
                    } catch (e: Exception) { err.compareAndSet(null, e) } finally { pending.decrementAndGet() }
                }
            }
            visit(rid)
            while (pending.get() > 0) Thread.sleep(50)
            pool.shutdown()
            err.get()?.let { throw it }
            all.sortedByDescending { it.time }
        }
        synchronized(devCache) { devCache[path] = System.currentTimeMillis() to list }
        return list
    }

    fun serverItem(ctx: Context, id: Long, scope: Int = ALL): Item? = db(ctx).rawQuery("SELECT id,name,size,time,folder,type,ck,unit,w,h FROM ${table(scope)} WHERE id=?", arrayOf(id.toString())).use { c ->
        if (!c.moveToFirst()) null else Item(c.getLong(0), c.getString(1), c.getLong(2), c.getLong(3), c.getString(5), c.getLong(4), c.getString(6), c.getLong(7), c.getInt(8), c.getInt(9), 1, false)
    }
    /** 서버 폴더 경로 (한 번 물어본 것은 적어 둠) */
    fun folderPath(ctx: Context, id: Long): String {
        db(ctx).rawQuery("SELECT path FROM fold WHERE id=?", arrayOf(id.toString())).use { c -> if (c.moveToFirst()) return c.getString(0) }
        val p = try { Photos(ctx).folder(Photos.TEAM, id).path } catch (e: Exception) { return "?" }
        db(ctx).insertWithOnConflict("fold", null, ContentValues().apply { put("id", id); put("path", p) }, SQLiteDatabase.CONFLICT_REPLACE)
        return p
    }

    /**
     * 이름이 다를 때 같은 사진으로 볼 찍은 때: 몇 초 안쪽으로 같음 (시간대 차이로 정확히 몇 시간 어긋난 것도 — 여행 중 찍은 사진 등).
     * 크기가 같고 하루 안쪽이면 같다고 보던 것은 너무 느슨해서(크기만 같은 다른 사진을 '이미 있음'으로 건너뛸 수 있음) 고침
     */
    fun sameMoment(a: Long, b: Long): Boolean {
        val d = Math.abs(a - b); if (d > 15 * 3600) return false
        val r = d % 3600
        return r <= 5 || 3600 - r <= 5
    }

    /** 이 휴대폰 파일이 서버(그 범위)에 있나 */
    fun matchOnServer(ctx: Context, p: Phone, scope: Int = ALL): Match? {
        if (!hasServer(ctx, scope)) return null
        val ix = idx(ctx, scope)
        ix.byNameSize[p.name.lowercase() + "|" + p.size]?.let { id -> serverItem(ctx, id, scope)?.let { return Match(it, "이름·크기") } }
        val t = p.srvTime
        val cands = ix.bySize[p.size]
        if (cands != null && p.size >= 50_000) cands.firstOrNull { sameMoment(ix.time[it] ?: 0, t) }?.let { best -> serverItem(ctx, best, scope)?.let { return Match(it, "크기·찍은 때") } }   // 아주 작은 파일은 크기만으로는 믿지 않음
        // 원본 우선: 이름과 찍은 때가 같으면 크기가 달라도(휴대폰에서 편집·회전 등) 서버 원본과 같은 사진으로 봄 — 편집본은 따로 올리지 않음
        ix.byName[p.name.lowercase()]?.firstOrNull { sameMoment(ix.time[it] ?: 0, t) }?.let { id -> serverItem(ctx, id, scope)?.let { return Match(it, "이름·찍은 때 (편집 전 원본)") } }
        return null
    }

    // ---------- 휴대폰 목록 ----------
    @Volatile private var phone: List<Phone>? = null
    private var phByNameSize = HashMap<String, Phone>()
    private var phBySize = HashMap<Long, ArrayList<Phone>>()
    private var phByName = HashMap<String, ArrayList<Phone>>()
    private var phoneAt = 0L

    /** 휴대폰의 모든 사진·동영상 (30초 동안은 다시 읽지 않음). 권한이 없으면 빈 목록 */
    fun phone(ctx: Context, force: Boolean = false): List<Phone> {
        val now = System.currentTimeMillis()
        phone?.let { if (!force && now - phoneAt < 30_000) return it }
        if (ctx.checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) != android.content.pm.PackageManager.PERMISSION_GRANTED) return phone ?: emptyList()   // 권한 전: 모름
        val out = ArrayList<Phone>()
        try {
            for ((uri, video) in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI to 0, MediaStore.Video.Media.EXTERNAL_CONTENT_URI to 1))
                ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.IS_PENDING), null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        if (c.getInt(6) == 1) continue
                        val size = c.getLong(3); if (size <= 0) continue
                        val taken = if (c.isNull(4) || c.getLong(4) <= 0) c.getLong(5) * 1000 else c.getLong(4)
                        out += Phone(c.getLong(0) * 2 + video, video == 1, c.getString(1) ?: "", c.getString(2) ?: "", size, taken)
                    }
                }
        } catch (e: SecurityException) { }
        out.sortByDescending { it.taken }
        val bn = HashMap<String, Phone>(); val bs = HashMap<Long, ArrayList<Phone>>(); val bnm = HashMap<String, ArrayList<Phone>>()
        for (p in out) { bn.putIfAbsent(p.name.lowercase() + "|" + p.size, p); bs.getOrPut(p.size) { ArrayList(1) } += p; bnm.getOrPut(p.name.lowercase()) { ArrayList(1) } += p }
        synchronized(this) { phone = out; phByNameSize = bn; phBySize = bs; phByName = bnm; phoneAt = now }
        return out
    }

    /** 서버의 이 사진이 휴대폰에도 있나 (격자의 표시용 — 빠르게) */
    fun phoneHas(it: Item): Boolean {
        if (phone == null) return false
        if (phByNameSize.containsKey(it.name.lowercase() + "|" + it.size)) return true
        if (phByName[it.name.lowercase()]?.any { p -> sameMoment(p.srvTime, it.time) } == true) return true   // 원본 우선: 휴대폰에서 편집돼 크기만 다른 같은 사진
        if (it.size < 50_000) return false
        return phBySize[it.size]?.any { p -> sameMoment(p.srvTime, it.time) } == true
    }
    val phoneLoaded get() = phone != null
    /** 휴대폰에 있는 똑같은 파일 (이름·크기가 모두 같은 것만) — 서버에서 받지 않고 바로 보여 주기용 */
    fun phoneSame(it: Item): Phone? = if (phone == null || it.size <= 0) null else synchronized(this) { phByNameSize[it.name.lowercase() + "|" + it.size] }

    /** 서버의 이 사진과 같은 휴대폰 파일들 (이름·크기가 같거나, 크기가 같고 찍은 때가 같은 것) — 지울 때 함께 지우기용 */
    fun phoneCopies(it: Item): List<Phone> {
        val l = synchronized(this) { (phBySize[it.size].orEmpty() + phByName[it.name.lowercase()].orEmpty()).distinctBy { p -> p.key } }
        return l.filter { p -> (p.name.equals(it.name, ignoreCase = true) && (p.size == it.size || sameMoment(p.srvTime, it.time))) || (p.size == it.size && it.size >= 50_000 && sameMoment(p.srvTime, it.time)) }
    }

    /** 백업 기록에 '올림·이미 있음' 으로 적힌 휴대폰 파일 번호 */
    private fun doneKeys(ctx: Context): Set<Long> = try {
        Backup.db(ctx).rawQuery("SELECT id FROM media WHERE state=1", null).use { c -> HashSet<Long>(c.count).apply { while (c.moveToNext()) add(c.getLong(0)) } }
    } catch (e: Exception) { emptySet() }

    /**
     * 서버에 없는 휴대폰 파일 (백업 안 됨): 백업 폴더 목록에도, (읽어 둔 적이 있으면) 서버 전체 목록에도 없고, 백업 기록에도 없는 것.
     * 어느 목록도 아직 읽지 않았으면 null
     */
    fun phoneOnly(ctx: Context): List<Phone>? {
        val b = hasServer(ctx, BACKUP); val a = hasServer(ctx, ALL)
        if (!b && !a) return null
        val done = doneKeys(ctx)
        return phone(ctx).filter { it.key !in done && (!b || matchOnServer(ctx, it, BACKUP) == null) && (!a || matchOnServer(ctx, it, ALL) == null) }
    }
}
