package kr.artchijun.myphoto

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.MediaStore
import android.text.TextUtils
import android.util.Size
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import java.util.concurrent.Executors

/** 휴대폰 안 중복: 이름·크기가 같은 파일이 휴대폰 두 폴더 이상에 있는 것 */
object PhoneDups {
    fun sets(ctx: android.content.Context, force: Boolean = true): List<List<Library.Phone>> =
        Library.phone(ctx, force).groupBy { it.name.lowercase() + "|" + it.size }.values
            .filter { l -> l.map { rel(it) }.distinct().size > 1 }
    fun count(ctx: android.content.Context) = try { sets(ctx, force = false).size } catch (e: Exception) { 0 }
    fun rel(p: Library.Phone) = p.rel.trimEnd('/')
    /** 남길 순서: DCIM 0 · Pictures 1 · Download·KakaoTalk·그 밖 2 (같으면 경로가 짧은 것) */
    fun rank(rel: String): Int {
        val r = rel.lowercase()
        return when { "kakaotalk" in r || r.startsWith("download") -> 2; r.startsWith("dcim") -> 0; r.startsWith("pictures") -> 1; else -> 2 }
    }
}

/**
 * 중복 정리 — 휴대폰. 열면 바로 찾음 (서버 필요 없음)
 *   폴더 짝마다 카드 하나: 남김/지움 폴더 + [⇄ 바꾸기] + 사진 줄(가로로 넘김)
 *   사진을 누르면 그 사진만 남김/지움 폴더를 뒤바꿈, 길게 누르면 사본들을 크게 봄
 *   [휴지통으로] → 안드로이드 휴지통 (30일 안에 되살림)
 */
class PhoneDupActivity : Activity() {
    override fun attachBaseContext(base: android.content.Context) { super.attachBaseContext(Ui.wrap(base)) }
    private lateinit var ui: Ui
    private lateinit var body: LinearLayout
    private lateinit var sumLabel: android.widget.TextView
    private lateinit var sumSub: android.widget.TextView
    private lateinit var go: android.widget.Button
    private val bg = Executors.newSingleThreadExecutor()
    private val thumbs = Executors.newFixedThreadPool(3)

    /** 폴더 짝 하나: 폴더들(남길 순서로), 사진 묶음들 */
    private class Pair(val rels: List<String>, val sets: List<List<Library.Phone>>) { var keep = 0 }
    private var pairs: List<Pair> = emptyList()
    private val flipped = HashSet<Long>()   // 사진마다 뒤바꾼 것 (첫 사본의 번호)
    private var pending: List<Library.Phone> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this)
        window.statusBarColor = ui.panel; window.navigationBarColor = ui.panel
        val top = ui.row(ui.iconBtn(Glyph("back", ui.text), "뒤로") { finish() },
            ui.label("중복 정리 — 휴대폰", 18f, ui.text, bold = true).apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(4) } })
            .apply { setBackgroundColor(ui.panel); setPadding(ui.dp(4), ui.dp(4), ui.dp(8), ui.dp(4)) }
        body = ui.col().apply { setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(24)) }
        sumLabel = ui.label("", 15f, ui.text, bold = true); sumSub = ui.label("", 12f, ui.sub)
        go = ui.button("휴지통으로") { trash() }
        val bottom = ui.row(ui.col(sumLabel, sumSub).apply { layoutParams = ui.lp(0, weight = 1f) }, go.apply { layoutParams = LinearLayout.LayoutParams(-2, ui.dp(48)) })
            .apply { setBackgroundColor(ui.panel); setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(10)) }
        val root = ui.col(top, GripScroll(this).apply { addView(body); layoutParams = ui.lp(h = 0, weight = 1f); setBackgroundColor(ui.bg) }, bottom)
        ui.insets(root)
        setContentView(root)
        load()
    }
    override fun onDestroy() { super.onDestroy(); bg.shutdownNow(); thumbs.shutdownNow() }

    private fun load() {
        body.removeAllViews(); body.addView(ui.label("휴대폰 사진을 살펴보는 중…", 14f, ui.sub).apply { setPadding(ui.dp(4), ui.dp(16), 0, 0) })
        go.isEnabled = false
        bg.execute {
            val sets = try { PhoneDups.sets(this) } catch (e: Exception) { emptyList() }
            val ps = sets.groupBy { l -> l.map { PhoneDups.rel(it) }.distinct().sortedWith(compareBy({ PhoneDups.rank(it) }, { it.length }, { it })) }
                .map { (rels, l) -> Pair(rels, l.sortedByDescending { s -> s.maxOf { it.taken } }) }
                .sortedByDescending { it.sets.size }
            runOnUiThread { if (!isFinishing) { pairs = ps; flipped.clear(); draw() } }
        }
    }

    /** 이 사진 묶음에서 남길 폴더 */
    private fun keepRel(p: Pair, set: List<Library.Phone>): String {
        val k = if (set[0].key in flipped) (p.keep + 1) % p.rels.size else p.keep
        return p.rels[k]
    }
    private fun drops(): List<Library.Phone> = pairs.flatMap { p -> p.sets.flatMap { set ->
        val k = keepRel(p, set); val keepOne = set.first { PhoneDups.rel(it) == k }
        set.filter { it !== keepOne }
    } }

    private fun pill(t: String, keep: Boolean) = ui.label(t, 12f, if (keep) ui.onAccent else 0xFFFFFFFF.toInt(), bold = true).apply {
        background = ui.round(if (keep) ui.accent else ui.red, 10); setPadding(ui.dp(8), ui.dp(2), ui.dp(8), ui.dp(2)) }
    private fun folder(t: String) = ui.label(t, 13f, ui.text).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.START; setPadding(ui.dp(6), 0, ui.dp(10), 0) }

    private fun draw() {
        body.removeAllViews()
        val total = pairs.sumOf { it.sets.size }
        body.addView(ui.label(if (total == 0) "휴대폰 안에 중복 사진이 없습니다." else
            "같은 사진이 휴대폰 두 폴더 이상에 있는 것 ${"%,d".format(total)}장. 폴더 짝마다 어느 쪽을 남길지 고르세요. 사진을 누르면 그 사진만 뒤바뀌고, 길게 누르면 크게 봅니다.", 13f, ui.sub).apply { setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4)) })
        for (p in pairs) body.addView(card(p))
        val d = drops()
        sumLabel.text = if (d.isEmpty()) "지울 것 없음" else "지울 것 ${"%,d".format(d.size)}장"
        sumSub.text = if (d.isEmpty()) "" else Fmt.size(d.sumOf { it.size }) + " · 휴대폰 휴지통 30일"
        go.isEnabled = d.isNotEmpty(); go.alpha = if (d.isEmpty()) 0.5f else 1f
    }

    private fun card(p: Pair): View {
        val keep = p.rels[p.keep]
        val head = ui.row(
            ui.label(p.rels.joinToString("  ↔  "), 14f, ui.text, bold = true).apply { setSingleLine(); ellipsize = TextUtils.TruncateAt.END; layoutParams = ui.lp(0, weight = 1f) },
            ui.label("${"%,d".format(p.sets.size)}장", 14f, ui.accent, bold = true).apply { setPadding(ui.dp(8), 0, 0, 0) })
        val others = p.rels.filter { it != keep }
        val kd = ui.row(pill("남김", true), folder(keep).apply { layoutParams = ui.lp(0, weight = 1f) },
            pill("지움", false), folder(others.joinToString(", ")).apply { layoutParams = ui.lp(0, weight = 1f) },
            ui.label("⇄ 바꾸기", 13f, ui.text).apply {
                background = ui.press(ui.round(0, 14, ui.line), 14); setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5))
                setOnClickListener { p.keep = (p.keep + 1) % p.rels.size; p.sets.forEach { flipped -= it[0].key }; draw() } })
            .apply { setPadding(0, ui.dp(8), 0, ui.dp(8)) }
        val w = ui.dp(72)
        val strip = ui.row()
        for (set in p.sets.take(80)) {
            val flip = set[0].key in flipped
            val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = ui.round(ui.panel2, 6); clipToOutline = true }
            val uri = set[0].uri; iv.tag = uri
            thumbs.execute { val b = try { contentResolver.loadThumbnail(uri, Size(200, 200), null) } catch (x: Exception) { null }; if (b != null) runOnUiThread { if (!isFinishing && iv.tag == uri) iv.setImageBitmap(b) } }
            val cell = FrameLayout(this).apply {
                addView(iv, FrameLayout.LayoutParams(w, w))
                if (flip) addView(ui.label("⇄ " + keepRel(p, set).substringAfterLast('/'), 10.5f, ui.onAccent, bold = true).apply {
                    background = ui.round(ui.accent, 6); setPadding(ui.dp(4), ui.dp(1), ui.dp(4), ui.dp(1)); setSingleLine(); ellipsize = TextUtils.TruncateAt.END; maxWidth = w - ui.dp(8) },
                    FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(ui.dp(4), 0, 0, ui.dp(4)) })
                setPadding(0, 0, ui.dp(6), 0); foreground = ui.press(null, 6)
                setOnClickListener { if (!flipped.remove(set[0].key)) flipped += set[0].key; draw() }
                setOnLongClickListener { ViewerActivity.open(this@PhoneDupActivity, set.map { it.toItem() }, 0, Photos.TEAM); true }
            }
            strip.addView(cell)
        }
        if (p.sets.size > 80) strip.addView(ui.label("외 ${"%,d".format(p.sets.size - 80)}장", 12f, ui.sub).apply { setPadding(ui.dp(6), ui.dp(26), ui.dp(6), 0) })
        return ui.col(head, kd, HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(strip) }).apply {
            background = ui.round(ui.panel, 14); setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12)); layoutParams = ui.lp(top = 10) }
    }

    private fun trash() {
        val d = drops(); if (d.isEmpty()) return
        pending = d
        try {
            val req = MediaStore.createTrashRequest(contentResolver, d.map { it.uri }, true)
            @Suppress("DEPRECATION") startIntentSenderForResult(req.intentSender, 61, null, 0, 0, 0)
        } catch (e: Exception) { Toast.makeText(this, "휴지통으로 옮기지 못했습니다: ${e.message}", Toast.LENGTH_LONG).show() }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(code, result, data)
        if (code != 61) return
        if (result != RESULT_OK) { Toast.makeText(this, "지우지 않았습니다", Toast.LENGTH_SHORT).show(); return }
        val bytes = pending.sumOf { it.size }
        Backup.forget(this, pending.map { it.key })
        Backup.log(this, "휴대폰 중복 정리: ${pending.size}개를 휴지통으로 (${Fmt.size(bytes)})")
        Toast.makeText(this, "${pending.size}개를 휴지통으로 옮겼습니다 (${Fmt.size(bytes)})", Toast.LENGTH_LONG).show()
        pending = emptyList()
        load()
    }
}
