package kr.artchijun.myphoto

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 백업 화면: 한눈에 상태 (완료·남음·실패, 지금 올리는 파일, 마지막 성공), 지금 백업·멈추기, 실패 다시 시도,
 * 설정 (켜기, 올릴 기기 폴더, 휴대폰 폴더 고르기, 와이파이·충전·동영상·연/월 폴더), 최근 기록
 */
class BackupActivity : Activity() {
    override fun attachBaseContext(base: android.content.Context) { super.attachBaseContext(Ui.wrap(base)) }
    override fun dispatchTouchEvent(e: android.view.MotionEvent): Boolean { Sheet.track(e); return super.dispatchTouchEvent(e) }   // 팝업 카드를 누른 자리 근처에
    private lateinit var ui: Ui
    private lateinit var st: Backup.Settings
    private val bg = Executors.newSingleThreadExecutor()
    private val h = Handler(Looper.getMainLooper())
    private lateinit var body: LinearLayout
    private lateinit var stateBig: TextView
    private lateinit var stateSub: TextView
    private lateinit var bar: ProgressBar
    private lateinit var cur: TextView
    private lateinit var curBox: LinearLayout
    private lateinit var curThumb: android.widget.ImageView
    private lateinit var curName: TextView
    private lateinit var curWhere: TextView
    private lateinit var nextBox: LinearLayout
    private lateinit var countRow: LinearLayout
    private var curKey = 0L
    /** 지금 올리는 파일들 (한번에 여러 개): 휴대폰 번호 → 그 줄 */
    private lateinit var actBox: LinearLayout
    private lateinit var actHead: TextView
    private class ActRow(val root: View, val thumb: android.widget.ImageView, val name: TextView, val where: TextView, val info: TextView, val bar: ProgressBar)
    private val actRows = HashMap<Long, ActRow>()
    private lateinit var logBox: LinearLayout
    private val df = SimpleDateFormat("M월 d일 HH:mm", Locale.KOREA)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this); st = Backup.Settings(this)
        window.statusBarColor = ui.panel; window.navigationBarColor = ui.panel
        val top = ui.row(ui.iconBtn(Glyph("back", ui.text), "뒤로") { finish() }, ui.label("사진 백업", 18f, ui.text, bold = true).apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(4) } })
            .apply { setBackgroundColor(ui.panel); setPadding(ui.dp(4), ui.dp(4), ui.dp(8), ui.dp(4)) }
        body = ui.col().apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32)) }
        val root = ui.col(top, GripScroll(this).apply { addView(body); layoutParams = ui.lp(h = 0, weight = 1f); setBackgroundColor(ui.bg) })
        ui.insets(root)
        setContentView(root)
        build()
    }

    override fun onResume() { super.onResume(); tick() }
    override fun onPause() { super.onPause(); h.removeCallbacksAndMessages(null) }
    override fun onDestroy() { super.onDestroy(); bg.shutdownNow() }

    private fun card(vararg kids: View) = ui.col(*kids).apply { background = ui.round(ui.panel2, 12); setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14)); layoutParams = ui.lp(top = 12) }
    private fun head(s: String) = ui.label(s, 13f, ui.accent, bold = true).apply { layoutParams = ui.lp(top = 20) }

    /** 켜고 끄는 줄: 제목 + 짧은 설명 */
    private fun toggle(title: String, desc: String, on: Boolean, set: (Boolean) -> Unit): View {
        val sw = Switch(this).apply { isChecked = on }
        val v = ui.row(ui.col(ui.label(title, 15f, ui.text), ui.label(desc, 12.5f, ui.sub)).apply { layoutParams = ui.lp(0, weight = 1f) }, sw)
            .apply { setPadding(0, ui.dp(8), 0, ui.dp(8)); background = ui.press(null) }
        sw.setOnCheckedChangeListener { _, b -> set(b) }
        v.setOnClickListener { sw.toggle() }
        return v
    }
    private fun item(title: String, desc: String, onClick: () -> Unit) =
        ui.row(ui.col(ui.label(title, 15f, ui.text), ui.label(desc, 12.5f, ui.sub)).apply { layoutParams = ui.lp(0, weight = 1f) }, android.widget.ImageView(this).apply { setImageDrawable(Glyph("chev", ui.sub)); layoutParams = LinearLayout.LayoutParams(ui.dp(18), ui.dp(18)) })
            .apply { setPadding(0, ui.dp(10), 0, ui.dp(10)); background = ui.press(null); setOnClickListener { onClick() } }

    private fun build() {
        body.removeAllViews()
        // ---- 상태 ----
        stateBig = ui.label("", 22f, ui.text, bold = true)
        stateSub = ui.label("", 13.5f, ui.sub).apply { layoutParams = ui.lp(top = 4) }
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000; layoutParams = ui.lp(top = 12); visibility = View.GONE }
        cur = ui.label("", 12.5f, ui.sub).apply { setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.END; visibility = View.GONE }
        // 지금 올리는 파일: 썸네일 · 이름 · 휴대폰 폴더 → 서버 폴더 · 보낸 양·빠르기·남은 시간
        curThumb = android.widget.ImageView(this).apply { scaleType = android.widget.ImageView.ScaleType.CENTER_CROP; background = ui.round(ui.panel, 8); clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(ui.dp(56), ui.dp(56)).apply { rightMargin = ui.dp(12) } }
        curName = ui.label("", 14.5f, ui.text, bold = true).apply { setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }
        curWhere = ui.label("", 12f, ui.sub).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }
        curBox = ui.row(curThumb, ui.col(ui.label("지금 올리는 중", 12f, ui.accent, bold = true), curName, curWhere, cur).apply { layoutParams = ui.lp(0, weight = 1f) })
            .apply { layoutParams = ui.lp(top = 14); gravity = Gravity.TOP; visibility = View.GONE }
        nextBox = ui.col().apply { layoutParams = ui.lp(top = 10); visibility = View.GONE }
        actHead = ui.label("", 12f, ui.accent, bold = true)
        actBox = ui.col(actHead).apply { layoutParams = ui.lp(top = 14); visibility = View.GONE }
        actRows.clear()
        // 개수: 기다림 · 올림 · 이미 있음 · 실패 — 누르면 파일 목록
        countRow = ui.row().apply { layoutParams = ui.lp(top = 12) }
        val now = ui.button("지금 백업") { startNow() }.apply { layoutParams = LinearLayout.LayoutParams(0, ui.dp(46), 1f).apply { rightMargin = ui.dp(8) } }
        val stop = ui.button("멈추기", primary = false) { BackupService.stopAsked = true; Backup.requestStop(this); tick() }.apply { layoutParams = LinearLayout.LayoutParams(0, ui.dp(46), 1f) }
        val free = ui.button("공간 확보 — 백업된 사진을 휴대폰에서 지우기", primary = false) { startActivity(android.content.Intent(this, FreeUpActivity::class.java)) }.apply { layoutParams = ui.lp(h = ui.dp(46), top = 8) }
        body.addView(card(stateBig, stateSub, countRow, actBox, curBox, bar, nextBox, ui.row(now, stop).apply { layoutParams = ui.lp(top = 14) }, free,
            ui.button("파일별 백업 기록 보기", primary = false) { startActivity(android.content.Intent(this, BackupListActivity::class.java)) }.apply { layoutParams = ui.lp(h = ui.dp(46), top = 8) }))

        // ---- 설정 ----
        body.addView(head("설정"))
        body.addView(card(
            toggle("자동 백업", "새 사진이 생기면 알아서 올림 (앱을 닫아도)", st.on) { b -> st.on = b; if (b) askPermissions(); BackupSchedule.schedule(this); tick() },
            item("올릴 곳", "공유 공간 / " + st.root.ifEmpty { "(정해 주세요)" } + "  — 예전 시놀로지 포토 백업과 같은 폴더면 이미 있는 사진은 건너뜀") { askRoot() },
            item("백업할 휴대폰 폴더", BucketPickActivity.describe(st.buckets).ifEmpty { "(고르지 않음)" }) { pickBuckets() },
            toggle("와이파이에서만", "모바일 데이터를 쓰지 않음", st.wifiOnly) { b -> st.wifiOnly = b; BackupSchedule.schedule(this) },
            toggle("충전 중에만", "배터리를 아낌", st.chargingOnly) { b -> st.chargingOnly = b; BackupSchedule.schedule(this) },
            item("한번에 올리기", "${st.parallel}개씩 함께 올림 — 많을수록 빠르지만 와이파이·NAS 가 느리면 1~2개가 나음") { askParallel() },
            toggle("동영상도", "끄면 사진만 올림", st.videos) { b -> st.videos = b; rulesChanged() },
            toggle("연/월 폴더로 나누기", "…/Camera/2026/11 처럼 찍은 달마다 폴더", st.byMonth) { b -> st.byMonth = b; rulesChanged() },
            item("서버 위치 맞추기", "백업된 사진의 서버 자리를 휴대폰 폴더와 같게 맞춥니다 (휴대폰에서 다른 폴더로 옮긴 사진 등). 먼저 무엇을 옮길지 보여 드리고, 누르셔야 옮깁니다") { startActivity(android.content.Intent(this, AlignActivity::class.java)) },
            item("배터리 최적화 빼기", if (ignoringBattery()) "빠져 있음 — 배경에서도 끊기지 않음" else "권장 — 휴대폰이 배경 백업을 멈추지 않게") { askBattery() },
        ))

        // ---- 실패 ----
        body.addView(head("실패한 파일"))
        val failBox = ui.col()
        body.addView(card(failBox, ui.button("실패한 것 다시 시도", primary = false) { Backup.retryFailed(this); startNow() }.apply { layoutParams = ui.lp(h = ui.dp(44), top = 10) }))
        bg.execute {
            val f = Backup.failures(this)
            runOnUiThread {
                if (f.isEmpty()) failBox.addView(ui.label("없음", 13.5f, ui.sub))
                f.take(30).forEach { (p, e) -> failBox.addView(ui.col(ui.label(p, 13.5f, ui.text).apply { setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }, ui.label(e, 12f, ui.red)).apply { setPadding(0, ui.dp(4), 0, ui.dp(4)) }) }
            }
        }

        // ---- 기록 ----
        body.addView(head("최근 기록"))
        logBox = ui.col()
        body.addView(card(logBox))
    }

    private fun tick() {
        h.removeCallbacksAndMessages(null)
        bg.execute {
            val c = try { Backup.counts(this) } catch (e: Exception) { null }
            val next = try { Backup.entries(this, 0, 5) } catch (e: Exception) { emptyList() }
            val log = try { Backup.recentLog(this, 40) } catch (e: Exception) { emptyList() }
            val block = Backup.blocker(this)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                val p = Backup.current
                stateBig.text = when {
                    !st.on -> "자동 백업 꺼짐"
                    Backup.running -> "백업 중"
                    c != null && c.waiting == 0 && c.failed == 0 -> "모두 백업됨"
                    block != null -> block
                    else -> "대기 중"
                }
                stateSub.text = "마지막 성공: " + (if (st.lastOk > 0) df.format(Date(st.lastOk)) else "아직 없음") +
                    (if (c != null && c.waitBytes > 0) "  ·  남은 양 ${Fmt.size(c.waitBytes)}" else "") +
                    (if (st.lastMsg.isNotEmpty()) "\n" + st.lastMsg else "")
                if (c != null) paintCounts(c)
                val acts = Backup.active
                if (acts.isEmpty() && p != null && p.total == 0) {   // 올리기 전 준비 (서버 목록 읽기 등)
                    actBox.visibility = View.VISIBLE; actHead.text = p.name
                    actRows.values.forEach { actBox.removeView(it.root) }; actRows.clear()
                } else if (acts.isNotEmpty()) {
                    actBox.visibility = View.VISIBLE
                    val now = System.currentTimeMillis()
                    var total = 0.0
                    val keys = acts.map { it.key }.toSet()
                    actRows.keys.filter { it !in keys }.forEach { k -> actBox.removeView(actRows.remove(k)!!.root) }
                    for (a in acts) {
                        val row = actRows.getOrPut(a.key) { newActRow(a.key).also { actBox.addView(it.root) } }
                        val sec = (now - a.started) / 1000.0
                        val speed = if (sec > 0.5 && a.bytes > 0) a.bytes / sec else 0.0
                        total += speed
                        val left = if (speed > 0) ((a.size - a.bytes) / speed).toLong() else -1
                        row.name.text = (if (a.key % 2 == 1L) "동영상 · " else "") + a.name
                        row.where.text = "휴대폰 ${a.rel.trimEnd('/').ifEmpty { "(맨 위)" }}  →  서버 ${a.target}"
                        row.info.text = "${Fmt.size(a.bytes)} / ${Fmt.size(a.size)}" + (if (speed > 0) "  ·  ${Fmt.size(speed.toLong())}/s" else "") +
                            (if (left >= 0) "  ·  " + (if (left < 60) "${left}초 남음" else "약 ${(left + 59) / 60}분 남음") else "")
                        row.bar.progress = if (a.size > 0) (a.bytes * 1000 / a.size).toInt() else 0
                    }
                    val all = acts.first().total
                    actHead.text = "지금 올리는 중 — ${acts.size}개 함께" + (if (all > 0) "  ·  ${minOf(acts.maxOf { it.done }, all)}/$all 번째" else "") +
                        (if (total > 0) "  ·  합계 ${Fmt.size(total.toLong())}/s" else "")
                } else { actBox.visibility = View.GONE; actRows.values.forEach { actBox.removeView(it.root) }; actRows.clear() }
                bar.visibility = View.GONE; cur.visibility = View.GONE; curBox.visibility = View.GONE
                // 다음 차례
                nextBox.removeAllViews()
                val upcoming = next.filter { e -> acts.none { it.key == e.key } }.take(3)
                if (upcoming.isNotEmpty() && (Backup.running || (c?.waiting ?: 0) > 0)) {
                    nextBox.visibility = View.VISIBLE
                    nextBox.addView(ui.label(if (Backup.running) "다음 차례" else "올릴 차례 (기다림)", 12f, ui.sub, bold = true))
                    upcoming.forEach { e -> nextBox.addView(ui.label("· ${if (e.video) "동영상 " else ""}${e.name}   ${e.rel.trimEnd('/')} · ${Fmt.size(e.size)}", 12.5f, ui.text).apply { setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.MIDDLE; setPadding(0, ui.dp(2), 0, 0) }) }
                } else nextBox.visibility = View.GONE
                logBox.removeAllViews()
                if (log.isEmpty()) logBox.addView(ui.label("아직 없음", 13.5f, ui.sub))
                log.forEach { (t, m) -> logBox.addView(ui.row(ui.label(df.format(Date(t)), 12f, ui.sub).apply { layoutParams = LinearLayout.LayoutParams(ui.dp(92), -2) }, ui.label(m, 12.5f, ui.text).apply { layoutParams = ui.lp(0, weight = 1f) }).apply { setPadding(0, ui.dp(3), 0, ui.dp(3)); gravity = Gravity.TOP }) }
            }
        }
        h.postDelayed({ tick() }, if (Backup.running) 1000 else 4000)
    }

    /** 개수 칩: 기다림 · 올림 · 이미 있음 · 실패 (누르면 그 목록) */
    private fun paintCounts(c: Backup.Counts) {
        countRow.removeAllViews()
        val other = c.done - c.uploaded - c.skipped   // 예전 기록 (어떻게 끝났는지 모름)
        listOf(Triple("기다림", c.waiting, 0), Triple("올림", c.uploaded + other, 1), Triple("이미 있음", c.skipped, 2), Triple("실패", c.failed, 3)).forEach { (name, n, tab) ->
            countRow.addView(ui.col(ui.label("%,d".format(n), 17f, if (tab == 3 && n > 0) ui.red else ui.text, bold = true).apply { gravity = Gravity.CENTER },
                ui.label(name, 11.5f, ui.sub).apply { gravity = Gravity.CENTER }).apply {
                gravity = Gravity.CENTER; layoutParams = LinearLayout.LayoutParams(0, ui.dp(58), 1f).apply { if (tab < 3) rightMargin = ui.dp(6) }
                background = ui.press(ui.round(ui.panel, 10), 10)
                setOnClickListener { startActivity(android.content.Intent(this@BackupActivity, BackupListActivity::class.java).putExtra("tab", tab)) }
            })
        }
    }
    private fun newActRow(key: Long): ActRow {
        val th = android.widget.ImageView(this).apply { scaleType = android.widget.ImageView.ScaleType.CENTER_CROP; background = ui.round(ui.panel, 8); clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)).apply { rightMargin = ui.dp(12) } }
        val name = ui.label("", 14f, ui.text, bold = true).apply { setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }
        val where = ui.label("", 11.5f, ui.sub).apply { setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }
        val info = ui.label("", 12f, ui.sub).apply { setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.END }
        val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000; layoutParams = ui.lp(top = 2) }
        val root = ui.row(th, ui.col(name, where, info, pb).apply { layoutParams = ui.lp(0, weight = 1f) }).apply { gravity = Gravity.TOP; layoutParams = ui.lp(top = 10) }
        loadThumb(key, th)
        return ActRow(root, th, name, where, info, pb)
    }

    private fun loadThumb(key: Long, iv: android.widget.ImageView) {
        iv.setImageDrawable(null)
        val uri = android.content.ContentUris.withAppendedId(if (key % 2 == 1L) android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI else android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, key / 2)
        Thumbs.loadLocal(iv, uri.toString()) {}
    }

    private fun askParallel() {
        val names = listOf(Sheet.Opt("1개씩", sub = "하나 끝나면 다음"), Sheet.Opt("2개씩"), Sheet.Opt("3개씩", sub = "기본"), Sheet.Opt("4개씩"))
        Sheet.choose(this, ui, "한번에 몇 개씩 올릴까요", names, st.parallel - 1) { w ->
            st.parallel = w + 1; build(); tick()   // 다음 백업부터 (도는 중이면 다음 묶음부터)
        }
    }

    /** 백업 규칙(폴더·올릴 곳·동영상·연/월)을 바꾸면 바로: 목록을 다시 세고, 돌고 있는 백업은 알아서 다시 셈, 안 돌고 있으면 곧 시작 */
    private fun rulesChanged() {
        bg.execute {
            try { Backup.scan(this) } catch (e: Exception) { }
            runOnUiThread { tick(); if (st.on && !Backup.running && Backup.Settings(this).pausedUntil < System.currentTimeMillis()) BackupSchedule.soon(this, 2_000) }
        }
    }

    private fun startNow() {
        if (!st.on) { st.on = true; BackupSchedule.schedule(this); build() }
        if (!hasMediaPermission()) { askPermissions(); return }
        if (st.root.isEmpty()) { askRoot(); return }
        BackupService.start(this); tick()
    }

    // ---------- 고르기 ----------
    private fun askRoot() {
        // 공유 공간 맨 위 폴더들 중에서 고르거나 새 이름
        val spin = AlertDialog.Builder(this).setMessage("폴더 목록을 읽는 중…").show()
        bg.execute {
            val names = try { Photos(this).folders(Photos.TEAM, 1).map { it.name } } catch (e: Exception) { emptyList() }
            runOnUiThread {
                spin.dismiss()
                val items = names.map { Sheet.Opt(it) } + Sheet.Opt("＋ 새 이름…", sub = "공유 공간에 새 기기 폴더 만들기")
                Sheet.choose(this, ui, "올릴 기기 폴더 (공유 공간)", items, names.indexOf(st.root)) { i ->
                    if (i < names.size) { st.root = names[i]; build(); rulesChanged() }
                    else {
                        val e = ui.input("예: JUN PHONE", Build.MODEL ?: "")
                        AlertDialog.Builder(this).setTitle("새 기기 폴더 이름").setView(ui.col(e).apply { setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0) })
                            .setPositiveButton("확인") { _, _ -> e.text.toString().trim().takeIf { it.isNotEmpty() }?.let { st.root = it; build(); rulesChanged() } }.setNegativeButton("그만", null).show()
                    }
                }
            }
        }
    }

    private fun pickBuckets() {
        if (!hasMediaPermission()) { askPermissions(); return }
        @Suppress("DEPRECATION") startActivityForResult(Intent(this, BucketPickActivity::class.java), 51)
    }
    @Deprecated("") override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(req, res, data)
        if (req == 51 && res == RESULT_OK) { build(); rulesChanged() }
    }

    // ---------- 권한 ----------
    private fun hasMediaPermission(): Boolean = if (Build.VERSION.SDK_INT >= 33)
        checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
    else checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun askPermissions() {
        val want = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33) { want += Manifest.permission.READ_MEDIA_IMAGES; want += Manifest.permission.READ_MEDIA_VIDEO; want += Manifest.permission.POST_NOTIFICATIONS }
        else want += Manifest.permission.READ_EXTERNAL_STORAGE
        want += Manifest.permission.ACCESS_MEDIA_LOCATION
        val missing = want.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 7)
    }
    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) { super.onRequestPermissionsResult(code, perms, res); build(); tick() }

    private fun ignoringBattery() = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
    @android.annotation.SuppressLint("BatteryLife")
    private fun askBattery() {
        if (ignoringBattery()) return
        try { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }
        catch (e: Exception) { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }

    /** 서버 위치 맞추기: 먼저 계획을 보여 주고, [옮기기]를 눌러야 서버에서 옮김 */
    private fun align(full: Boolean = false) {
        val wait = android.app.ProgressDialog(this).apply { setMessage("서버와 휴대폰의 사진 자리를 견주는 중… (처음에는 서버 목록을 읽느라 몇 분 걸릴 수 있음)"); setCancelable(false); show() }
        val h = android.os.Handler(mainLooper)
        val tick = object : Runnable { override fun run() { if (!wait.isShowing) return; Backup.current?.let { wait.setMessage(it.name) }; h.postDelayed(this, 700) } }
        h.post(tick)
        Thread {
            val r = try { Result.success(Backup.align(this, dry = true, full = full)) } catch (e: Exception) { Result.failure<Backup.Align>(e) }
            runOnUiThread {
                wait.dismiss()
                if (isFinishing) return@runOnUiThread
                val a = r.getOrElse { android.app.AlertDialog.Builder(this).setTitle("서버 위치 맞추기").setMessage("하지 못했습니다: ${it.message ?: it.javaClass.simpleName}").setPositiveButton("확인", null).show(); return@runOnUiThread }
                fun short(p: String) = p.removePrefix("/" + st.root + "/").removePrefix("/" + st.root).ifEmpty { "(맨 위)" }
                val lines = a.pairs.entries.sortedByDescending { it.value }.joinToString("\n") { val (from, to) = it.key.split('\t'); "· ${short(from)} → ${short(to)}   ${"%,d".format(it.value)}장" }
                val keptLines = a.kept.entries.sortedByDescending { it.value }.take(8).joinToString("\n") { "· ${short(it.key)}   ${"%,d".format(it.value)}장" }
                val msg = "백업된 사진 ${"%,d".format(a.checked)}장을 살폈습니다" + (if (a.skipped > 0) " (전에 제자리로 확인한 ${"%,d".format(a.skipped)}장은 건너뜀)" else "") + ".\n\n" +
                    (if (a.total == 0) "옮길 것이 없습니다." else "서버에서 이렇게 옮깁니다 (지금 서버 폴더 → 휴대폰과 같은 폴더, 다시 올리지 않고 자리만 바꿈):\n$lines") +
                    (if (a.kept.isNotEmpty()) "\n\n휴대폰에 없는 서버 폴더(옛 백업 등)에 있어 그대로 둔 것 ${"%,d".format(a.kept.values.sum())}장:\n$keptLines" else "") +
                    (if (a.dup > 0) "\n\n서버에 같은 사진이 이미 두 군데 있어 그대로 둔 것: ${"%,d".format(a.dup)}장" else "") +
                    (if (a.phoneDup > 0) "\n\n휴대폰에 같은 사진이 여러 폴더에 있어 그대로 둔 것: ${"%,d".format(a.phoneDup)}장 (서버 사본은 하나라 어느 쪽으로도 옮기지 않음)" else "") +
                    (if (a.clash > 0) "\n\n옮길 폴더에 이름만 같은 다른 사진이 있어 못 옮기는 것: ${"%,d".format(a.clash)}장" else "") +
                    "\n\n${st.root} 폴더 밖의 서버 사진은 건드리지 않습니다. 서버에서 지우는 일은 하지 않습니다."
                val b = android.app.AlertDialog.Builder(this).setTitle("서버 위치 맞추기").setMessage(msg)
                if (a.total > 0) b.setPositiveButton("${"%,d".format(a.total)}장 옮기기") { _, _ -> alignRun(full) }.setNegativeButton("그만", null) else b.setPositiveButton("확인", null)
                if (!full && a.skipped > 0) b.setNeutralButton("전체 다시 견주기") { _, _ -> align(full = true) }   // 서버에서 직접 폴더를 바꿨을 때
                b.show()
            }
        }.start()
    }
    private fun alignRun(full: Boolean = false) {
        val wait = android.app.ProgressDialog(this).apply { setMessage("서버에서 옮길 사진을 다시 확인하는 중…\n(화면을 켜 두세요)"); setCancelable(false); show() }
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val h = android.os.Handler(mainLooper)
        val tick = object : Runnable { override fun run() { if (!wait.isShowing) return; Backup.current?.let { wait.setMessage(it.name + "\n\n화면을 켜 두세요. 멈춰도 옮긴 것은 그대로입니다") }; h.postDelayed(this, 700) } }
        h.post(tick)
        Thread {
            val r = try { val a = Backup.align(this, dry = false, full = full); "서버 위치 맞추기를 마쳤습니다 (${"%,d".format(a.total)}장 옮기기 시도). 폴더마다 옮긴 장수는 아래 최근 기록에 있습니다" } catch (e: Exception) { "하지 못했습니다: ${e.message ?: e.javaClass.simpleName}" }
            runOnUiThread { wait.dismiss(); window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); if (!isFinishing) { android.widget.Toast.makeText(this, r, android.widget.Toast.LENGTH_LONG).show(); build() } }
        }.start()
    }

}
