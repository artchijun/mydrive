package kr.artchijun.myphoto

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/**
 * 첫 화면: 아래 탭 [사진 · 폴더 · 인물 · 장소 · 분류 · 백업]. 위 줄은 제목 + 설정.
 *   사진: 공유 공간 전체를 날짜별 격자로 (새것부터).  폴더: 시놀로지 포토의 폴더 그대로.
 *   인물·장소: 시놀로지가 묶어 둔 것.  분류: 휴대폰이 사진을 종류로 나눈 것 (Tags).  사진을 길게 누르면 고르기 → 즐겨찾기·지우기
 *   사진 탭 위 칩 [♥ 즐겨찾기]: 즐겨찾기한 사진만 모아 봄
 */
class MainActivity : Activity() {
    override fun attachBaseContext(base: android.content.Context) { super.attachBaseContext(Ui.wrap(base)) }
    override fun dispatchTouchEvent(e: android.view.MotionEvent): Boolean { Sheet.track(e); return super.dispatchTouchEvent(e) }   // 팝업 카드를 누른 자리 근처에
    private lateinit var ui: Ui
    private lateinit var ph: Photos
    private val net = Executors.newFixedThreadPool(5)   // 사진 목록 쪽을 여럿 함께 받음
    private lateinit var content: FrameLayout
    private lateinit var title: TextView
    private lateinit var topBar: LinearLayout
    private lateinit var selBar: LinearLayout
    private lateinit var selCount: TextView
    private lateinit var tabBar: LinearLayout
    private var tab = 0
    /** 탭마다 화면 쌓기 (폴더 → 하위 폴더 → 사진) */
    private val stacks = Array(5) { ArrayList<Pair<String, View>>() }
    private val ns = Photos.TEAM
    private val tabs = listOf("image" to "사진", "folder" to "폴더", "person" to "인물", "place" to "장소", "tag" to "정리", "backup" to "백업")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this); ph = Photos(this)
        if (!Prefs(this).loggedIn) { startActivity(Intent(this, LoginActivity::class.java)); finish(); return }
        window.statusBarColor = ui.panel; window.navigationBarColor = ui.panel

        title = ui.label("사진", 19f, ui.text, bold = true).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.START }
        topBar = ui.row(
            ui.iconBtn(Glyph("back", ui.text), "뒤로") { back() }.apply { visibility = View.GONE; tag = "back" },
            title.apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(12) } },
            ui.iconBtn(Glyph("refresh", ui.text), "새로 고침") { refresh() },
            ui.iconBtn(Glyph("more", ui.text), "메뉴") {}.also { b -> b.setOnClickListener { menu(b) } },
        ).apply { setBackgroundColor(ui.panel); setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4)); minimumHeight = ui.dp(56) }
        selCount = ui.label("", 17f, ui.text, bold = true)
        selBar = ui.row(
            ui.iconBtn(Glyph("close", ui.text), "고르기 끝") { grid()?.clearSelection() },
            selCount.apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(8) } },
            ui.iconBtn(Glyph("selectall", ui.text), "모두 고르기") { grid()?.selectAll() },
            ui.iconBtn(Glyph("heart", ui.text), "즐겨찾기") { favSelected() },
            ui.iconBtn(Glyph("download", ui.text), "휴대폰에 저장") { saveSelected() },
            ui.iconBtn(Glyph("trash", ui.text), "지우기") { deleteSelected() },
        ).apply { setBackgroundColor(ui.select); setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4)); minimumHeight = ui.dp(56); visibility = View.GONE }
        content = FrameLayout(this).apply { setBackgroundColor(ui.bg) }
        tabBar = ui.row().apply { setBackgroundColor(ui.panel); setPadding(0, ui.dp(4), 0, ui.dp(4)) }
        tabs.forEachIndexed { i, (g, name) ->
            tabBar.addView(ui.col(ImageView(this).apply { layoutParams = LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)).apply { gravity = Gravity.CENTER_HORIZONTAL } },
                ui.label(name, 11.5f, ui.sub).apply { gravity = Gravity.CENTER }).apply {
                layoutParams = LinearLayout.LayoutParams(0, ui.dp(54), 1f); gravity = Gravity.CENTER; background = ui.press(null)
                setOnClickListener { select(i) }
            })
        }
        val root = ui.col(FrameLayout(this).apply { addView(topBar); addView(selBar, FrameLayout.LayoutParams(-1, -1)) }, content.apply { layoutParams = ui.lp(h = 0, weight = 1f) }, savePanel(), tabBar)
        ui.insets(root)
        setContentView(root)
        select(0)
        BackupSchedule.schedule(this)
        Update.checkOnStart(this)
   // 하루 두 번까지 새 판 확인 → 있으면 앱 안에서 받아 설치
    }

    override fun onPause() { super.onPause(); if (::saveCard.isInitialized) saveCard.removeCallbacks(saveTick) }
    override fun onResume() {
        super.onResume()
        if (!::saveCard.isInitialized) return   // 로그인 화면으로 넘어가는 중
        saveTick.run()
        // 뷰어에서 지우거나 즐겨찾기를 바꾼 것 반영
        val g = grid() ?: return
        if (ViewerActivity.removed.isNotEmpty()) { g.removeItems(ViewerActivity.removed.toSet()); ViewerActivity.removed.clear() }
        if (ViewerActivity.changed.isNotEmpty()) { ViewerActivity.changed.values.forEach { g.update(it) }; ViewerActivity.changed.clear() }
    }
    override fun onDestroy() { super.onDestroy(); net.shutdownNow() }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (grid()?.selecting == true) { grid()?.clearSelection(); return }
        if (tab < 5 && stacks[tab].size > 1) { back(); return }
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    // ---------- 탭·화면 쌓기 ----------
    private fun select(i: Int) {
        if (i == 5) { startActivity(Intent(this, BackupActivity::class.java)); return }
        if (i == 4) { startActivity(Intent(this, SortActivity::class.java)); return }   // 정리: 아래 줄에서 한 번에 (카메라 사진을 내 폴더로 나눠 담기)
        tab = i
        for (k in 0 until tabBar.childCount) {
            val c = tabBar.getChildAt(k) as LinearLayout
            val on = k == i
            (c.getChildAt(0) as ImageView).setImageDrawable(Glyph(tabs[k].first, if (on) ui.accent else ui.sub))
            (c.getChildAt(1) as TextView).setTextColor(if (on) ui.accent else ui.sub)
        }
        if (stacks[i].isEmpty()) push(when (i) {
            0 -> "사진" to timelinePage()
            1 -> "폴더" to folderPage(1, "폴더")
            2 -> "인물" to personPage()
            3 -> "장소" to placePage()
            else -> "분류" to classifyPage()
        }) else show()
    }

    private fun push(p: Pair<String, View>) { stacks[tab] += p; show() }
    private fun back() { if (stacks[tab].size > 1) { stacks[tab].removeAt(stacks[tab].size - 1); show() } }
    private fun show() {
        val (t, v) = stacks[tab].last()
        content.removeAllViews(); (v.parent as? ViewGroup)?.removeView(v)
        content.addView(v, FrameLayout.LayoutParams(-1, -1))
        title.text = t
        topBar.findViewWithTag<View>("back").visibility = if (stacks[tab].size > 1) View.VISIBLE else View.GONE
        onSel(grid()?.selected?.size ?: 0)
    }
    private fun grid(): PhotoView? = if (tab < 5) stacks[tab].lastOrNull()?.second.let { (it as? PhotoView) ?: (it as? GridPage)?.grid } else null
    private fun refresh() {
        val top = stacks[tab].lastOrNull() ?: return
        (top.second as? GridPage)?.onRefresh?.invoke()   // 백업 상태도 다시 대조
        grid()?.reload() ?: run {
            stacks[tab].removeAt(stacks[tab].size - 1)
            select(tab)   // 맨 위 화면이면 다시 만들기
        }
    }

    /** 위 줄 메뉴 → 도구 시트: 휴대폰 공간 · 서버 · 보기 (휴대폰 중복은 장수를 바로 셈) */
    private fun menu(anchor: View) {
        fun go(c: Class<*>) = startActivity(Intent(this, c))
        val phoneDup = Sheet.Item("중복 정리 — 휴대폰", "같은 사진이 휴대폰 두 폴더에", "copy", 0x334D3F2A) { go(PhoneDupActivity::class.java) }
        Sheet.menu(this, ui, null, listOf(
            Sheet.Section("휴대폰 공간", listOf(
                Sheet.Item("공간 확보", "백업된 사진을 휴대폰에서 지우기", "trash", 0x332F7D4A) { go(FreeUpActivity::class.java) },
                phoneDup)),
            Sheet.Section("서버", listOf(
                Sheet.Item("중복 정리 — 서버", "서버에 두 번 올라간 사진", "copy", 0x332A6A9D) { go(DupActivity::class.java) },
                Sheet.Item("서버 위치 맞추기", "서버 폴더를 휴대폰 폴더와 같게", "move", 0x332A6A9D) { go(AlignActivity::class.java) })),
            Sheet.Section("보기", listOf(
                Sheet.Item("종류별로 보기", "문서·음식·풍경 … 서버 사진", "tag", 0x336A2A9D) { if (tab < 5) push("종류별" to classifyPage()) },
                Sheet.Item("설정", null, "settings") { go(SettingsActivity::class.java) })),
        ), anchor)
        net.execute { val n = PhoneDups.count(this); runOnUiThread { phoneDup.setRight(if (n > 0) "%,d장".format(n) else "없음") } }
    }

    private fun onSel(n: Int) {
        selBar.visibility = if (n > 0) View.VISIBLE else View.GONE
        (stacks.getOrNull(tab)?.lastOrNull()?.second as? GridPage)?.floating?.visibility = if (n > 0) View.GONE else View.VISIBLE
        selCount.text = "${n}장 고름"
    }

    private fun photoGrid(grouped: Boolean, filter: Map<String, Any>, load: ((Int, Int) -> List<Item>)? = null): PhotoGrid =
        PhotoGrid(this, ui, net, ns, grouped, load ?: { off, lim -> ph.list(ns, off, lim, filter) }, { list, i -> ViewerActivity.open(this, list, i, ns) }, { n -> onSel(n) }).apply { onPull = { refresh() } }

    /** 인물·장소·폴더의 사진: 전체 사진과 같은 격자 (오른쪽 막대로 어느 해든 바로 · 연도/월/일) */
    private fun timelineFor(filter: Map<String, Any>): View {
        lateinit var page: GridPage
        val units = listOf("year" to "연도", "month" to "월", "day" to "일")
        val on = if (ui.dark) 0xFF4A4A4A.toInt() else 0xFFDDE3EC.toInt()
        val pill = ui.row().apply {
            background = ui.round(if (ui.dark) 0xF2303030.toInt() else 0xF7FFFFFF.toInt(), 26, stroke = if (ui.dark) 0 else ui.line)
            elevation = ui.dpf(8f); val q = ui.dp(5); setPadding(q, q, q, q)
        }
        fun paint() {
            for (k in 0 until pill.childCount) {
                val sel = units[k].first == page.grid.unit
                (pill.getChildAt(k) as TextView).apply {
                    setTextColor(if (sel) ui.text else ui.sub); typeface = if (sel) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
                    background = if (sel) ui.round(on, 21) else ui.press(null, 21)
                }
            }
        }
        val tg = TimelineGrid(this, ui, net, ns, { list, i -> ViewerActivity.open(this, list, i, ns) }, { n -> onSel(n) }, { paint() }, filter)
        tg.setBottomSpace(ui.dp(76)); tg.onPull = { refresh() }
        units.forEach { (u, name) ->
            pill.addView(ui.label(name, 15f, ui.sub).apply {
                gravity = Gravity.CENTER; layoutParams = LinearLayout.LayoutParams(ui.dp(76), ui.dp(42))
                setOnClickListener { if (page.grid.unit != u) { page.grid.unit = u; paint() } }
            })
        }
        page = GridPage(this, tg, tg, pill)
        paint()
        return page
    }

    // ---------- 사진 (전체) ----------
    /** 전체 사진: 시놀로지 사진 앱처럼 날짜별 장수를 먼저 받아 전체 자리를 잡아 둔 격자(오른쪽 막대로 어느 해든 바로) +
     *  아래에 떠 있는 [연도 | 월 | 일] 고르기. 위의 백업 상태 칩을 고르면 그 상태만 모아 보는 격자로 바뀜 */
    private fun timelinePage(): View {
        val units = listOf("year" to "연도", "month" to "월", "day" to "일")
        val on = if (ui.dark) 0xFF4A4A4A.toInt() else 0xFFDDE3EC.toInt()
        val pill = ui.row().apply {
            background = ui.round(if (ui.dark) 0xF2303030.toInt() else 0xF7FFFFFF.toInt(), 26, stroke = if (ui.dark) 0 else ui.line)
            elevation = ui.dpf(8f); val q = ui.dp(5); setPadding(q, q, q, q)
        }
        lateinit var page: GridPage
        fun paint() {
            for (k in 0 until pill.childCount) {
                val sel = units[k].first == page.grid.unit
                (pill.getChildAt(k) as TextView).apply {
                    setTextColor(if (sel) ui.text else ui.sub); typeface = if (sel) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
                    background = if (sel) ui.round(on, 21) else ui.press(null, 21)
                }
            }
        }
        val tg = TimelineGrid(this, ui, net, ns, { list, i -> ViewerActivity.open(this, list, i, ns) }, { n -> onSel(n) }, { paint() })
        tg.setBottomSpace(ui.dp(76))
        tg.onPull = { refresh() }   // 위로 당겼다 놓으면: 사진 목록과 백업 상태를 다시
        var filtered: PhotoGrid? = null   // 백업 상태로 거른 격자 (칩을 고를 때 만듦)
        val holder = FrameLayout(this).apply { addView(tg, FrameLayout.LayoutParams(-1, -1)) }
        units.forEach { (u, name) ->
            pill.addView(ui.label(name, 15f, ui.sub).apply {
                gravity = Gravity.CENTER; layoutParams = LinearLayout.LayoutParams(ui.dp(76), ui.dp(42))
                setOnClickListener { if (page.grid.unit != u) { page.grid.unit = u; paint() } }
            })
        }
        // 위: 백업 상태로 거르기 [모두 | 백업됨 | 서버에만 | 백업 안 됨] + 대조 진행 줄
        val chips = ui.row().apply { setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6)) }
        val note = ui.label("", 12.5f, ui.sub).apply { setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(6)); visibility = View.GONE }
        val FAV = -1   // 즐겨찾기 칩
        val kinds = listOf(0 to "모두", FAV to "즐겨찾기") + StatusBadge.legend.map { (k, _) -> k to when (k) { Library.BOTH -> "백업됨"; Library.SERVER_ONLY -> "서버에만"; else -> "백업 안 됨" } }
        var favGrid: PhotoGrid? = null
        var status = 0
        var device = Prefs(this).str("photo_device", "")   // 장치(맨 위 폴더) — 빈 글이면 모두
        var devGrid: PhotoGrid? = null
        /** 지금 고른 상태·장치에 맞는 격자를 보임 */
        fun show() {
            page.grid.clearSelection(); holder.removeAllViews()
            val g: PhotoView = when {
                status == FAV -> favGrid ?: photoGrid(true, emptyMap()) { off, lim -> ph.favorites(ns, off, lim) }.apply { setBottomSpace(ui.dp(76)) }.also { favGrid = it }
                device.isNotEmpty() -> {
                    val dev = device
                    (devGrid ?: photoGrid(true, emptyMap()) { off, lim -> Library.deviceItems(this, dev).drop(off).take(lim) }.apply {
                        setBottomSpace(ui.dp(76))
                        if (dev == Library.backupRoot(this@MainActivity)) { mergePhone = true; net.execute { val l = Library.phoneOnly(this@MainActivity)?.map { it.toItem() }; runOnUiThread { phoneChanged(l) } } }
                    }.also { devGrid = it }).also { it.statusFilter = if (status == 0) 0 else status }
                }
                status == 0 -> tg
                else -> (filtered ?: photoGrid(true, emptyMap()).apply { mergePhone = true; setBottomSpace(ui.dp(76))
                    net.execute { val l = Library.phoneOnly(this@MainActivity)?.map { it.toItem() }; runOnUiThread { phoneChanged(l) } } }.also { filtered = it }).also { it.statusFilter = status }
            }
            g.unit = tg.unit
            holder.addView(g as View, FrameLayout.LayoutParams(-1, -1)); page.grid = g
            paint()
        }
        fun paintChips() {
            for (i in kinds.indices) {   // 칩 줄 끝의 '장치' 단추는 따로 칠함
                val sel = kinds[i].first == status
                val c = chips.getChildAt(i) as LinearLayout
                c.background = ui.press(ui.round(if (sel) ui.accent else ui.panel2, 17), 17)
                (c.getChildAt(c.childCount - 1) as TextView).setTextColor(if (sel) ui.onAccent else ui.text)
            }
        }
        kinds.forEach { (k, name) ->
            val c = ui.row().apply { setPadding(ui.dp(if (k == 0) 14 else 8), 0, ui.dp(14), 0); minimumHeight = ui.dp(34)
                layoutParams = LinearLayout.LayoutParams(-2, ui.dp(34)).apply { rightMargin = ui.dp(6) } }
            if (k == FAV) c.addView(ImageView(this).apply { setImageDrawable(Glyph("heart", 0xFFE5484D.toInt())) }, LinearLayout.LayoutParams(ui.dp(18), ui.dp(18)).apply { rightMargin = ui.dp(6) })
            else if (k != 0) c.addView(StatusBadge.view(this, ui).also { StatusBadge.set(it, k) }, LinearLayout.LayoutParams(ui.dp(20), ui.dp(20)).apply { rightMargin = ui.dp(6) })
            c.addView(ui.label(name, 13.5f, ui.text))
            c.setOnClickListener {
                if (status == k) return@setOnClickListener
                status = k; paintChips(); show()
            }
            chips.addView(c)
        }
        // 장치 고르기: 공유 공간 맨 위 폴더(JUN PHONE, JUN TAB …) — 다른 칩과 함께 걸림
        val devLabel = ui.label("", 13.5f, ui.text)
        fun paintDev() {
            devLabel.text = "장치: " + device.trimStart('/').ifEmpty { "모두" } + " ▾"
            devLabel.setTextColor(if (device.isEmpty()) ui.text else ui.onAccent)
            (devLabel.parent as? View)?.background = ui.press(ui.round(if (device.isEmpty()) ui.panel2 else ui.accent, 17), 17)
        }
        chips.addView(ui.row(devLabel).apply {
            setPadding(ui.dp(14), 0, ui.dp(14), 0); minimumHeight = ui.dp(34); gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-2, ui.dp(34)).apply { leftMargin = ui.dp(8) }
            setOnClickListener {
                net.execute {
                    val ds = try { Library.devices(this@MainActivity) } catch (e: Exception) { emptyList() }
                    runOnUiThread {
                        if (ds.isEmpty()) { Toast.makeText(this@MainActivity, "장치 폴더를 읽지 못했습니다", Toast.LENGTH_SHORT).show(); return@runOnUiThread }
                        val names = listOf("모두") + ds.map { it.trimStart('/') }
                        Sheet.choose(this@MainActivity, ui, "장치 (서버의 맨 위 폴더)", names, if (device.isEmpty()) 0 else ds.indexOf(device) + 1) { i ->
                            val nd = if (i == 0) "" else ds[i - 1]
                            if (nd != device) { device = nd; Prefs(this@MainActivity).putStr("photo_device", nd); devGrid = null; paintDev(); show() }
                        }
                    }
                }
            }
        })
        paintDev()
        paintChips()
        val strip = android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips); setBackgroundColor(ui.bg) }
        page = GridPage(this, ui.col(strip, note, holder.apply { layoutParams = ui.lp(h = 0, weight = 1f) }), tg, pill)
        paint()
        if (device.isNotEmpty()) show()   // 지난번 고른 장치
        val views = { listOfNotNull<PhotoView>(tg, filtered, favGrid, devGrid) }
        loadStatus(views, note)
        page.onRefresh = { loadStatus(views, note) }
        return page
    }

    /** 휴대폰 목록을 읽고, 서버 목록이 없거나 12시간 넘었으면 새로 읽어 대조 → 백업 안 된 사진을 끼워 넣음 */
    private fun loadStatus(views: () -> List<PhotoView>, note: TextView) {
        Thread {
            Library.phone(this, force = true)
            runOnUiThread { views().forEach { it.phoneChanged(null) } }
            // 백업 폴더(올릴 곳)만 읽어 대조 — 빠름. 서버 전체는 공간 확보에서 넓혀 볼 때만 읽음 (읽어 둔 것이 있으면 함께 씀)
            if (Library.backupRoot(this).isNotEmpty() && Library.stale(this, 12 * 3_600_000L, Library.BACKUP)) {
                var last = 0L
                try { Library.refreshServer(this, Library.BACKUP) { n, t ->
                    val now = System.currentTimeMillis(); if (now - last < 500) return@refreshServer; last = now
                    runOnUiThread { note.visibility = View.VISIBLE; note.text = "백업 폴더와 대조하는 중  폴더 ${-t}개 · 사진 ${"%,d".format(n)}장 — 끝나면 '백업 안 됨' 사진이 보입니다" }
                } } catch (e: Exception) { runOnUiThread { note.visibility = View.VISIBLE; note.text = "백업 폴더와 대조하지 못했습니다: ${e.message}" } }
            }
            val only = Library.phoneOnly(this)?.map { it.toItem() }
            runOnUiThread { if (only != null) { if (note.text.startsWith("백업 폴더와 대조하는 중")) note.visibility = View.GONE; views().forEach { it.phoneChanged(only) } } }
        }.start()
    }

    // ---------- 폴더 ----------
    private fun folderPage(id: Long, name: String): View {
        val list = ListView(this).apply { divider = null; setBackgroundColor(ui.bg) }
        val wrap = FrameLayout(this).apply { addView(list); addView(ProgressBar(this@MainActivity), FrameLayout.LayoutParams(ui.dp(40), ui.dp(40), Gravity.CENTER)) }
        net.execute {
            val r = try { Result.success(ph.folders(ns, id)) } catch (e: Exception) { Result.failure(e) }
            runOnUiThread {
                wrap.removeViewAt(1)
                r.onFailure { e -> wrap.addView(ui.label(e.message ?: "읽지 못했습니다", 14f, ui.sub).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(-1, -1)) }
                r.onSuccess { subs ->
                    if (subs.isEmpty() && id != 1L) {   // 하위 폴더가 없으면 바로 사진
                        stacks[tab].removeAt(stacks[tab].size - 1); push(name to timelineFor(mapOf("folder_id" to id))); return@onSuccess
                    }
                    val rows = ArrayList<Folder?>(); if (id != 1L) rows += null; rows.addAll(subs)
                    val ad = object : BaseAdapter() {
                        override fun getCount() = rows.size
                        override fun getItem(p: Int) = rows[p]
                        override fun getItemId(p: Int) = p.toLong()
                        override fun getView(p: Int, cv: View?, parent: ViewGroup): View {
                            val f = rows[p]
                            // 줄을 재활용 (스크롤할 때마다 새로 만들지 않음 → 부드럽게)
                            val row = (cv as? LinearLayout) ?: ui.row(
                                ImageView(this@MainActivity).apply { background = ui.round(ui.panel2, 10); clipToOutline = true; layoutParams = LinearLayout.LayoutParams(ui.dp(52), ui.dp(52)) },
                                ui.label("", 15.5f, ui.text).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.MIDDLE; layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(14) } },
                                ImageView(this@MainActivity).apply { setImageDrawable(Glyph("chev", ui.sub)); layoutParams = LinearLayout.LayoutParams(ui.dp(18), ui.dp(18)) })
                                .apply { setPadding(ui.dp(14), ui.dp(6), ui.dp(12), ui.dp(6)); background = ui.press(null) }
                            val iv = row.getChildAt(0) as ImageView
                            iv.scaleType = ImageView.ScaleType.CENTER_CROP
                            if (f == null) { iv.tag = null; iv.scaleType = ImageView.ScaleType.CENTER; iv.setImageDrawable(Glyph("image", ui.accent)) }
                            else if (f.cover != null) Thumbs.load(iv, ns, f.cover.first, f.cover.second, "sm") else { iv.tag = null; iv.scaleType = ImageView.ScaleType.CENTER; iv.setImageDrawable(Glyph("folder", ui.sub)) }
                            (row.getChildAt(1) as TextView).apply { text = f?.name ?: "이 폴더의 사진"; setTextColor(if (f == null) ui.accent else ui.text) }
                            return row
                        }
                    }
                    list.adapter = ad
                    list.isFastScrollEnabled = rows.size > 40   // 폴더가 많으면 오른쪽 손잡이로 빨리
                    list.setOnItemClickListener { _, _, p, _ ->
                        if (p >= rows.size) return@setOnItemClickListener   // 아래 안내 줄
                        val f = rows[p]
                        if (f == null) push(name to timelineFor(mapOf("folder_id" to id)))
                        else push(f.name to folderPage(f.id, f.name))
                    }
                    // 길게 누르면: 폴더째 지우기
                    list.setOnItemLongClickListener { _, _, p, _ ->
                        val f = rows.getOrNull(p) ?: return@setOnItemLongClickListener false
                        Sheet.menu(this, ui, f.name, listOf(Sheet.Section(null, listOf(
                            Sheet.Item("폴더째 지우기", "이 폴더와 안의 사진을 서버에서 지움 (먼저 한 번 더 물음)", "trash", red = true) { deleteFolder(f) { rows.remove(f); ad.notifyDataSetChanged() } }))))
                        true
                    }
                    if (rows.any { it != null }) list.addFooterView(ui.label("폴더를 길게 누르면 폴더째 지울 수 있습니다", 12.5f, ui.sub).apply { gravity = Gravity.CENTER; setPadding(0, ui.dp(14), 0, ui.dp(24)) }, null, false)
                }
            }
        }
        return wrap
    }

    /** 폴더째 지우기: 안에 몇 장·하위 폴더 몇 개인지 먼저 세어 보여 주고 확인받은 뒤 */
    private fun deleteFolder(f: Folder, done: () -> Unit) {
        var stop = false
        val wait = AlertDialog.Builder(this).setTitle("폴더 안을 세는 중").setMessage(f.path).setNegativeButton("그만") { _, _ -> stop = true }.show()
        net.execute {
            val r = try { Result.success(ph.folderStats(ns, f.id) { stop }) } catch (e: Exception) { Result.failure(e) }
            runOnUiThread {
                if (stop || isFinishing) return@runOnUiThread
                wait.dismiss()
                r.onFailure { e -> Toast.makeText(this, "폴더를 읽지 못했습니다: ${e.message}", Toast.LENGTH_LONG).show() }
                r.onSuccess { (n, subs) ->
                    AlertDialog.Builder(this).setTitle("폴더째 지울까요?")
                        .setMessage("${f.path}\n\n사진·동영상 ${"%,d".format(n)}개" + (if (subs > 0) " · 하위 폴더 ${"%,d".format(subs)}개" else "") +
                            "\n\n시놀로지에서 폴더와 그 안의 파일을 모두 지웁니다. 공유 폴더 휴지통이 켜져 있으면 DSM 휴지통에서 되살릴 수 있습니다.")
                        .setPositiveButton("폴더째 지우기") { _, _ ->
                            net.execute {
                                val err = try { ph.deleteFolders(ns, listOf(f.id)); null } catch (e: Exception) { e.message ?: "오류" }
                                runOnUiThread {
                                    if (err != null) Toast.makeText(this, "지우지 못했습니다: $err", Toast.LENGTH_LONG).show()
                                    else { Toast.makeText(this, "${f.name} 폴더를 지웠습니다", Toast.LENGTH_SHORT).show(); done() }
                                }
                            }
                        }.setNegativeButton("그만", null).show()
                }
            }
        }
    }

    // ---------- 인물 · 장소 ----------
    private fun groupPage(load: () -> List<Group>, round: Boolean, open: (Group) -> Unit): View {
        val gv = GridView(this).apply { numColumns = if (round) 3 else 2; verticalSpacing = ui.dp(10); horizontalSpacing = ui.dp(10); setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12)); clipToPadding = false; setBackgroundColor(ui.bg); selector = android.graphics.drawable.ColorDrawable(0) }
        val wrap = FrameLayout(this).apply { addView(gv); addView(ProgressBar(this@MainActivity), FrameLayout.LayoutParams(ui.dp(40), ui.dp(40), Gravity.CENTER)) }
        net.execute {
            val r = try { Result.success(load()) } catch (e: Exception) { Result.failure(e) }
            runOnUiThread {
                wrap.removeViewAt(1)
                r.onFailure { e -> wrap.addView(ui.label(e.message ?: "읽지 못했습니다", 14f, ui.sub).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(-1, -1)) }
                r.onSuccess { gs ->
                    if (gs.isEmpty()) wrap.addView(ui.label("없습니다", 14f, ui.sub).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(-1, -1))
                    gv.adapter = object : BaseAdapter() {
                        override fun getCount() = gs.size
                        override fun getItem(p: Int) = gs[p]
                        override fun getItemId(p: Int) = p.toLong()
                        override fun getView(p: Int, cv: View?, parent: ViewGroup): View {
                            val g = gs[p]
                            val w = (parent.width - ui.dp(24) - ui.dp(10) * (gv.numColumns - 1)) / gv.numColumns
                            // 칸을 재활용 (스크롤할 때마다 새로 만들지 않음 → 부드럽게)
                            val cell = (cv as? LinearLayout) ?: ui.col(ImageView(this@MainActivity).apply {
                                scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true
                                background = if (round) GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(ui.panel2) } else ui.round(ui.panel2, 12)
                            }, ui.label("", 14f, ui.text).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.END; layoutParams = ui.lp(top = 6); if (round) gravity = Gravity.CENTER },
                                ui.label("", 12f, ui.sub).apply { setSingleLine(); if (round) gravity = Gravity.CENTER })
                            val iv = cell.getChildAt(0) as ImageView
                            iv.layoutParams = LinearLayout.LayoutParams(w, if (round) w else w * 3 / 4)
                            if (g.coverKey.isNotEmpty()) Thumbs.load(iv, ns, g.coverUnit, g.coverKey, "sm", g.thumbType) else { iv.tag = null; iv.setImageDrawable(null) }
                            (cell.getChildAt(1) as TextView).text = g.name.ifEmpty { "이름 없음" }
                            (cell.getChildAt(2) as TextView).text = "${g.count}장" + (if (g.sub.isNotEmpty() && g.sub != g.name) " · ${g.sub}" else "")
                            return cell
                        }
                    }
                    gv.setOnItemClickListener { _, _, p, _ -> open(gs[p]) }
                    gv.isFastScrollEnabled = gs.size > 30   // 많으면 오른쪽 손잡이로 빨리
                }
            }
        }
        return wrap
    }

    // ---------- 분류 (휴대폰이 종류로 나눈 것) ----------
    /** 위: 분석 상태 줄 + [분석 시작 / 멈춤]. 아래: 종류마다 표지·장수 → 누르면 그 종류의 사진 */
    private fun classifyPage(): View {
        val status = ui.label("", 13f, ui.sub).apply { layoutParams = ui.lp(0, weight = 1f) }
        val btn = ui.button("분석 시작", primary = false) {}.apply { textSize = 13f; minHeight = 0; minimumHeight = 0; setPadding(ui.dp(14), ui.dp(7), ui.dp(14), ui.dp(7)) }
        val bar = ui.row(status, btn).apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(12), ui.dp(8)); setBackgroundColor(ui.bg) }
        val holder = FrameLayout(this)
        var shown = -1   // 목록을 그렸을 때의 장수 (분석이 나아가면 다시 그림)
        fun list() {
            shown = Tags.progress.done
            holder.removeAllViews()
            holder.addView(groupPage({ Tags.groups(this).ifEmpty { throw IllegalStateException("아직 나눈 사진이 없습니다.\n위의 [분석 시작]을 누르면 사진을 종류별로 나눕니다.\n(사진은 휴대폰 밖으로 나가지 않습니다)") } }, false) { g ->
                val kind = Classify.kinds[g.id.toInt()].id
                push(g.name to photoGrid(true, emptyMap()) { off, lim -> Tags.items(this, kind, off, lim) })
            }, FrameLayout.LayoutParams(-1, -1))
        }
        fun paint(p: Tags.Progress) {
            btn.text = if (p.running) "멈춤" else if (p.done > 0) "새 사진 분석" else "분석 시작"
            status.text = when {
                p.error != null -> "분석이 멈췄습니다: ${p.error}"
                p.running -> "분석하는 중  ${"%,d".format(p.done)} / ${"%,d".format(p.total)}장" + (if (p.total > 0) "  (${p.done * 100L / p.total}%)" else "")
                p.done > 0 -> "${"%,d".format(p.done)}장을 종류별로 나눴습니다"
                else -> "사진을 종류별로 자동으로 나눕니다"
            }
            // 처음 몇 장이 나오면 바로, 그 뒤로는 2000장마다, 끝나면 한 번 더 목록을 새로
            if (!p.running || shown < 0 || p.done - shown >= (if (shown < 200) 50 else 2000)) list()
        }
        btn.setOnClickListener {
            if (Tags.isRunning) Tags.stop()
            else {
                val cm = getSystemService(android.net.ConnectivityManager::class.java)
                val go = { Tags.start(this); paint(Tags.Progress(Tags.progress.done, Tags.progress.total, true)) }
                if (cm?.isActiveNetworkMetered == true && Tags.count(this) == 0)
                    AlertDialog.Builder(this).setTitle("모바일 데이터로 분석할까요?").setMessage("사진마다 작은 미리보기(약 10KB)를 받습니다. 사진이 많으면 데이터가 꽤 듭니다 (1만 장에 약 100MB). Wi-Fi에서 하는 것이 좋습니다.")
                        .setPositiveButton("지금 분석") { _, _ -> go() }.setNegativeButton("나중에", null).show()
                else go()
            }
        }
        Tags.onProgress = { p -> runOnUiThread { if (!isFinishing) paint(p) } }
        val n = Tags.count(this)
        paint(if (Tags.isRunning) Tags.progress else Tags.Progress(n, n, false))
        // 이미 나눠 둔 것이 있으면: Wi-Fi 일 때 새로 들어온 사진만 조용히 이어서
        if (n > 0 && !Tags.isRunning && getSystemService(android.net.ConnectivityManager::class.java)?.isActiveNetworkMetered == false) Tags.start(this)
        // 새 사진 자동 정리(휴대폰 폴더로 나누기)로 가는 줄
        val sortOn = Sort.Settings(this).on
        val nSug = Sort.count(this, Sort.SUGGEST)
        val sortRow = ui.col(ui.button(if (nSug > 0) "사진 정리  ·  제안 ${"%,d".format(nSug)}장" else "사진 정리", primary = true) { startActivity(Intent(this@MainActivity, SortActivity::class.java)) },
            ui.label("카메라 폴더에 쌓인 사진을 내가 만든 폴더로 나눠 담습니다" + if (sortOn) " · 새로 찍는 사진 자동 살펴보기 켜짐" else "", 12.5f, ui.sub).apply { setPadding(0, ui.dp(6), 0, 0) })
            .apply { setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(10)); setBackgroundColor(ui.bg) }
        return ui.col(bar, holder.apply { layoutParams = ui.lp(h = 0, weight = 1f) })
    }

    private fun personPage(): View = groupPage({ ph.persons(ns) }, true) { g -> push(g.name.ifEmpty { "이름 없음" } to timelineFor(mapOf("person_id" to g.id))) }
    /** 장소: 위에 [목록 | 지도] — 지도에서는 장소마다 동그라미, 눌러서 사진 보기 */
    private fun placePage(): View {
        val openPlace: (Group) -> Unit = { g -> push(g.name to timelineFor(mapOf("geocoding_id" to g.id))) }
        val holder = FrameLayout(this)
        var places: List<Group>? = null
        val seg = ui.row().apply { setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8)); setBackgroundColor(ui.bg) }
        val modes = listOf("목록", "지도")
        val pf = Prefs(this)
        var mode = pf.int("place_mode", 0)
        fun show() {
            for (i in 0 until seg.childCount) (seg.getChildAt(i) as TextView).apply {
                val on = i == mode; setTextColor(if (on) ui.onAccent else ui.text); background = ui.press(ui.round(if (on) ui.accent else ui.panel2, 17), 17)
            }
            holder.removeAllViews()
            if (mode == 0) holder.addView(groupPage({ places ?: ph.places(ns).also { places = it } }, false, openPlace), FrameLayout.LayoutParams(-1, -1))
            else {
                val wait = ProgressBar(this)
                holder.addView(wait, FrameLayout.LayoutParams(ui.dp(40), ui.dp(40), Gravity.CENTER))
                net.execute {
                    val r = try { Result.success(places ?: ph.places(ns).also { places = it }) } catch (e: Exception) { Result.failure(e) }
                    runOnUiThread {
                        if (mode != 1) return@runOnUiThread
                        holder.removeAllViews()
                        r.onSuccess { holder.addView(PlaceMap(this, ui, ns, it, openPlace), FrameLayout.LayoutParams(-1, -1)) }
                        r.onFailure { e -> holder.addView(ui.label(e.message ?: "읽지 못했습니다", 14f, ui.sub).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(-1, -1)) }
                    }
                }
            }
        }
        modes.forEachIndexed { i, n ->
            seg.addView(ui.label(n, 14f, ui.text).apply {
                gravity = Gravity.CENTER; layoutParams = LinearLayout.LayoutParams(0, ui.dp(34), 1f).apply { if (i == 0) rightMargin = ui.dp(6) }
                setOnClickListener { if (mode != i) { mode = i; pf.putInt("place_mode", i); show() } }
            })
        }
        show()
        return ui.col(seg, holder.apply { layoutParams = ui.lp(h = 0, weight = 1f) })
    }

    // ---------- 고른 사진 ----------
    // ---------- 고른 사진을 휴대폰에 저장 (여러 장 함께) ----------
    private lateinit var saveCard: LinearLayout
    private lateinit var saveText: TextView
    private lateinit var saveBar: android.widget.ProgressBar
    /** 저장하는 동안 아래 탭 위에 뜨는 줄: 몇 장째 · 받은 양 · 진행 막대 · 멈추기 */
    private fun savePanel(): View {
        saveText = ui.label("", 13.5f, ui.text)
        saveBar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        saveCard = ui.row(
            ImageView(this).apply { setImageDrawable(Glyph("download", ui.accent)); layoutParams = LinearLayout.LayoutParams(ui.dp(22), ui.dp(22)) },
            ui.col(saveText, saveBar).apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(12) } },
            ui.iconBtn(Glyph("close", ui.sub), "저장 멈추기") { Saver.stop() },
        ).apply { setBackgroundColor(ui.panel2); setPadding(ui.dp(16), ui.dp(4), ui.dp(4), ui.dp(4)); visibility = View.GONE }
        return saveCard
    }
    private val saveTick = object : Runnable { override fun run() {
        val s = Saver.state
        if (s == null) { saveCard.visibility = View.GONE; return }
        if (s.finished) {
            saveCard.visibility = View.GONE; Saver.clear()
            Toast.makeText(this@MainActivity, s.summary() + (if (s.done.get() > 0) "\n갤러리의 Myphoto 앨범에 있습니다" else ""), Toast.LENGTH_LONG).show()
            stacks.forEach { st -> st.forEach { (_, v) -> ((v as? PhotoView) ?: (v as? GridPage)?.grid)?.phoneChanged(null) } }
            return
        }
        saveCard.visibility = View.VISIBLE
        saveText.text = if (s.stopped) "멈추는 중…" else "휴대폰에 저장 ${s.handled}/${s.total}  ·  ${Fmt.size(s.got.get())} / ${Fmt.size(s.bytes)}"
        saveBar.progress = if (s.bytes > 0) (s.got.get() * 1000 / s.bytes).toInt() else 0
        saveCard.postDelayed(this, 400)
    } }
    private fun saveSelected() {
        val g = grid() ?: return
        val sel = g.selectedItems().filter { it.local == null }
        if (sel.isEmpty()) { Toast.makeText(this, "고른 것은 모두 이미 휴대폰에 있습니다", Toast.LENGTH_SHORT).show(); return }
        val need = sel.sumOf { if (Library.phoneSame(it) != null) 0 else it.size }
        val free = android.os.Environment.getExternalStorageDirectory().usableSpace
        if (need > free - 200L * 1024 * 1024) { Toast.makeText(this, "휴대폰 공간이 모자랍니다 (필요 ${Fmt.size(need)} · 남음 ${Fmt.size(free)})", Toast.LENGTH_LONG).show(); return }
        fun go() {
            if (!Saver.start(this, ns, sel)) { Toast.makeText(this, "이미 저장하는 중입니다 — 끝난 뒤 다시 눌러 주세요", Toast.LENGTH_SHORT).show(); return }
            g.clearSelection(); saveCard.removeCallbacks(saveTick); saveTick.run()
        }
        if (need < 500L * 1024 * 1024) { go(); return }
        AlertDialog.Builder(this).setTitle("${sel.size}장을 휴대폰에 저장할까요?").setMessage("받을 양이 ${Fmt.size(need)}입니다. 와이파이에 연결돼 있는지 확인해 주세요.")
            .setPositiveButton("저장") { _, _ -> go() }.setNegativeButton("그만", null).show()
    }

    private fun favSelected() {
        val g = grid() ?: return
        val sel = g.selectedItems().filter { it.local == null }
        if (sel.isEmpty()) { Toast.makeText(this, "휴대폰에만 있는 사진은 즐겨찾기를 할 수 없습니다 (먼저 백업)", Toast.LENGTH_SHORT).show(); return }
        val on = !sel.all { it.fav }
        net.execute {
            val err = try { ph.setFavorite(ns, sel.map { it.id }, on); null } catch (e: Exception) { e.message }
            runOnUiThread {
                if (err != null) { Toast.makeText(this, "즐겨찾기를 바꾸지 못했습니다: $err", Toast.LENGTH_SHORT).show(); return@runOnUiThread }
                sel.forEach { g.update(it.copy(fav = on)) }; g.clearSelection()
                Toast.makeText(this, if (on) "즐겨찾기에 넣었습니다" else "즐겨찾기에서 뺐습니다", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 고른 사진 지우기. 휴대폰에도 같은 사진이 있으면 '휴대폰에서도 지우기'를 고를 수 있음 (고른 것은 기억) */
    private fun deleteSelected() {
        val g = grid() ?: return
        val all = g.selectedItems()
        val sel = all.filter { it.local == null }   // 휴대폰에만 있는 것(백업 안 됨)은 여기서 지우지 않음
        if (sel.isEmpty()) { Toast.makeText(this, "고른 것은 모두 휴대폰에만 있는 사진입니다 — 여기서는 지우지 않습니다", Toast.LENGTH_LONG).show(); return }
        net.execute {
            Library.phone(this)   // 휴대폰 목록 (30초 안에 읽었으면 그대로)
            val copies = sel.flatMap { Library.phoneCopies(it) }.distinctBy { it.key }
            runOnUiThread { askDelete(g, sel, all.size - sel.size, copies) }
        }
    }

    private var phoneDel: List<Library.Phone> = emptyList()   // 안드로이드 확인 창이 끝나면 정리할 것

    private fun askDelete(g: PhotoView, sel: List<Item>, skipped: Int, copies: List<Library.Phone>) {
        val pf = Prefs(this)
        val box = android.widget.CheckBox(this).apply {
            text = "휴대폰에서도 지우기 (같은 사진 ${copies.size}개)"; textSize = 15f; setTextColor(ui.text)
            isChecked = pf.bool("del_phone_too", false)
        }
        val hint = ui.label("켜면 시놀로지에서 지운 다음, 안드로이드가 휴대폰 사진을 지울지 한 번 더 묻습니다. 휴대폰에서 지운 사진은 되살릴 수 없습니다 (시놀로지 쪽은 휴지통이 켜져 있으면 되살릴 수 있음).", 12.5f, ui.sub)
            .apply { setPadding(ui.dp(32), 0, 0, 0) }
        val msg = ui.label("시놀로지에서 지웁니다. 공유 폴더 휴지통이 켜져 있으면 DSM 휴지통에서 되살릴 수 있습니다." +
            (if (skipped > 0) "\n\n휴대폰에만 있는(백업 안 된) ${skipped}장은 지우지 않습니다." else "") +
            (if (copies.isEmpty()) "\n\n휴대폰에는 같은 사진이 없습니다." else ""), 14.5f, ui.text)
        val body = ui.col(msg).apply { setPadding(ui.dp(24), ui.dp(8), ui.dp(24), 0) }
        if (copies.isNotEmpty()) { body.addView(box, ui.lp(top = 14)); body.addView(hint) }
        AlertDialog.Builder(this).setTitle("${sel.size}장을 지울까요?").setView(body)
            .setPositiveButton("지우기") { _, _ ->
                val phoneToo = copies.isNotEmpty() && box.isChecked
                if (copies.isNotEmpty()) pf.putBool("del_phone_too", box.isChecked)
                net.execute {
                    val err = try { sel.chunked(20).forEach { c -> ph.delete(ns, c.map { it.id }) }; null } catch (e: Exception) { e.message }
                    runOnUiThread {
                        if (err != null) { Toast.makeText(this, "지우지 못했습니다: $err", Toast.LENGTH_SHORT).show(); return@runOnUiThread }
                        g.removeItems(sel.map { it.id }.toSet())
                        if (phoneToo) deletePhone(copies)
                    }
                }
            }.setNegativeButton("그만", null).show()
    }

    /** 휴대폰 파일 지우기 — 안드로이드의 '지울까요?' 확인 창을 거침 */
    private fun deletePhone(list: List<Library.Phone>) {
        phoneDel = list
        try {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val req = android.provider.MediaStore.createDeleteRequest(contentResolver, list.map { it.uri })
                @Suppress("DEPRECATION") startIntentSenderForResult(req.intentSender, 46, null, 0, 0, 0)
            } else {   // 안드로이드 10: 하나씩 (이 앱이 만든 것이 아니면 실패할 수 있음)
                var n = 0
                list.forEach { p -> try { n += contentResolver.delete(p.uri, null, null) } catch (e: Exception) { } }
                phoneDeleted(n > 0)
            }
        } catch (e: Exception) { Toast.makeText(this, "휴대폰에서 지우지 못했습니다: ${e.message}", Toast.LENGTH_LONG).show() }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(code, result, data)
        if (code == 46) phoneDeleted(result == RESULT_OK)
    }

    private fun phoneDeleted(ok: Boolean) {
        val list = phoneDel; phoneDel = emptyList()
        if (!ok) { Toast.makeText(this, "시놀로지에서만 지웠습니다 (휴대폰 사진은 그대로)", Toast.LENGTH_LONG).show(); return }
        Backup.forget(this, list.map { it.key })   // 백업 기록에서도 빼기
        Toast.makeText(this, "휴대폰에서도 ${list.size}개를 지웠습니다", Toast.LENGTH_SHORT).show()
        net.execute { Library.phone(this, force = true); runOnUiThread { stacks.forEach { st -> st.forEach { (_, v) -> ((v as? PhotoView) ?: (v as? GridPage)?.grid)?.phoneChanged(null) } } } }
    }
}

/** 격자를 다른 것(아래에 떠 있는 연도·월·일 고르기 등)과 함께 담은 화면 — 격자를 찾을 수 있게 */
class GridPage(ctx: android.content.Context, content: View, var grid: PhotoView, val floating: View? = null) : FrameLayout(ctx) {
    var onRefresh: (() -> Unit)? = null
    init {
        addView(content, LayoutParams(-1, -1))
        floating?.let { addView(it, LayoutParams(-2, -2, android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL).apply { bottomMargin = (14 * ctx.resources.displayMetrics.density).toInt() }) }
    }
}
