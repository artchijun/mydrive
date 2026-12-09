package kr.artchijun.myphoto

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Size
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/** 새 사진 자동 정리: 제안 받아들이기 · 켜기 · 배울 폴더 고르기 · 옮기는 방식 · 미리 보기 · 옮긴 사진 되돌리기. 항목마다 짧은 설명 */
class SortActivity : Activity() {
    override fun attachBaseContext(base: android.content.Context) { super.attachBaseContext(Ui.wrap(base)) }
    private lateinit var ui: Ui
    private lateinit var st: Sort.Settings
    private lateinit var body: LinearLayout
    private val bg = Executors.newSingleThreadExecutor()
    private val thumbs = Executors.newFixedThreadPool(2)
    private var busy: String? = null   // 배우는 중·정리 중일 때 위에 보이는 글
    private var ideas: List<Sort.Idea> = emptyList()   // 새 폴더 제안 (뒤에서 계산해 둠)
    private var unseen = -1                            // 아직 보지 않은 예전 사진 수
    @Volatile private var quit = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this); st = Sort.Settings(this)
        window.statusBarColor = ui.panel; window.navigationBarColor = ui.panel
        val top = ui.row(ui.iconBtn(Glyph("back", ui.text), "뒤로") { finish() }, ui.label("새 사진 자동 정리", 18f, ui.text, bold = true).apply { layoutParams = ui.lp(0, weight = 1f).apply { leftMargin = ui.dp(4) } })
            .apply { setBackgroundColor(ui.panel); setPadding(ui.dp(4), ui.dp(4), ui.dp(8), ui.dp(4)) }
        body = ui.col().apply { setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32)) }
        val root = ui.col(top, ScrollView(this).apply { addView(body); layoutParams = ui.lp(h = 0, weight = 1f); setBackgroundColor(ui.bg) })
        ui.insets(root)
        setContentView(root)
    }
    override fun onResume() { super.onResume(); build(); refresh() }
    override fun onDestroy() { super.onDestroy(); quit = true; bg.shutdownNow(); thumbs.shutdownNow() }
    /** 새 폴더 제안·남은 예전 사진 수를 뒤에서 다시 셈 */
    private fun refresh() {
        if (!canRead()) return
        try { bg.execute {
            val i = try { Sort.ideas(this) } catch (e: Throwable) { emptyList() }
            val u = try { Sort.unseen(this) } catch (e: Throwable) { -1 }
            runOnUiThread { ideas = i; unseen = u; if (!isFinishing && busy == null) build() }
        } } catch (e: Exception) {}
    }
    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) { super.onRequestPermissionsResult(code, perms, res); build() }

    private fun head(s: String) = ui.label(s, 13f, ui.accent, bold = true).apply { layoutParams = ui.lp(top = 20) }
    private fun card(vararg kids: View) = ui.col(*kids).apply { background = ui.round(ui.panel2, 12); setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(6)); layoutParams = ui.lp(top = 10) }
    private fun item(title: String, desc: String, color: Int = ui.text, onClick: () -> Unit) =
        ui.col(ui.label(title, 15f, color), ui.label(desc, 12.5f, ui.sub)).apply { setPadding(0, ui.dp(10), 0, ui.dp(10)); background = ui.press(null); setOnClickListener { onClick() } }
    /** 작은 사진이 붙은 줄 */
    private fun photoItem(uri: Uri, title: String, desc: String, onClick: () -> Unit): View {
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = ui.round(ui.line, 6); clipToOutline = true; layoutParams = LinearLayout.LayoutParams(ui.dp(52), ui.dp(52)).apply { rightMargin = ui.dp(12) } }
        thumbs.execute { val b = try { contentResolver.loadThumbnail(uri, Size(160, 160), null) } catch (e: Exception) { null }; if (b != null) runOnUiThread { if (!isFinishing) iv.setImageBitmap(b) } }
        return ui.row(iv, ui.col(ui.label(title, 15f, ui.text), ui.label(desc, 12.5f, ui.sub)).apply { layoutParams = ui.lp(0, weight = 1f) })
            .apply { setPadding(0, ui.dp(8), 0, ui.dp(8)); background = ui.press(null); setOnClickListener { onClick() } }
    }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun time(t: Long) = SimpleDateFormat("M/d HH:mm", Locale.KOREA).format(Date(t))

    private fun canRead() = checkSelfPermission(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    private fun askRead() {
        val want = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.ACCESS_MEDIA_LOCATION, Manifest.permission.POST_NOTIFICATIONS)
                   else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.ACCESS_MEDIA_LOCATION)
        requestPermissions(want, 8)
    }
    private fun askAllFiles() {
        if (Build.VERSION.SDK_INT < 30) { toast("안드로이드 11 이상에서만 됩니다"); return }
        AlertDialog.Builder(this).setTitle("'모든 파일 접근' 권한")
            .setMessage("카메라가 찍은 사진을 다른 폴더로 옮기려면 이 권한이 필요합니다.\n\n다음 화면에서 Myphoto 를 '허용'으로 바꿔 주세요.\n\nMyphoto 는 이 권한으로 카메라 폴더의 새 사진을 옮기는 일만 합니다. 사진을 지우지 않습니다.")
            .setPositiveButton("설정 열기") { _, _ ->
                try { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))) }
                catch (e: Exception) { try { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } catch (e2: Exception) { toast("설정 화면을 열지 못했습니다") } }
            }.setNegativeButton("그만", null).show()
    }

    /** 뒤에서 하는 일 (배우기·정리·옮기기): 하는 동안 위에 글을 보이고, 끝나면 화면을 새로 */
    private fun work(what: String, job: () -> String?) {
        if (busy != null) { toast("하던 일이 끝난 뒤에 눌러 주세요"); return }
        busy = what; build()
        bg.execute {
            val msg = try { job() } catch (e: Throwable) { "하지 못했습니다: ${e.message ?: e.javaClass.simpleName}" }
            runOnUiThread { busy = null; if (!isFinishing) { if (msg != null) toast(msg); build(); refresh() } }
        }
    }
    private fun learning(p: Sort.LearnProgress) { if (p.total > 0) runOnUiThread { busy = "폴더의 사진에서 배우는 중  ${p.done} / ${p.total}장"; (body.getChildAt(0) as? android.widget.TextView)?.text = busy } }

    private fun looking(i: Int, n: Int) { if (i % 10 == 0) runOnUiThread { busy = "예전 사진을 살펴보는 중  $i / ${n}장"; (body.getChildAt(0) as? android.widget.TextView)?.text = busy } }

    private fun turn(on: Boolean) {
        if (on) {
            if (st.folders.isEmpty()) { toast("먼저 아래에서 배울 폴더를 골라 주세요"); return }
            if (!canRead()) { askRead(); return }
            st.since = System.currentTimeMillis()   // 지금부터 찍는 사진만
        }
        st.on = on
        SortSchedule.schedule(this)
        if (on) work("폴더의 사진에서 배우는 중…") { Sort.run(this, onLearn = ::learning); "켰습니다. 지금부터 찍는 사진에 폴더를 제안합니다" } else build()
    }

    private fun build() {
        body.removeAllViews()
        val on = st.on
        val folders = st.folders
        body.addView(ui.label(busy ?: "내가 폴더에 나눠 담아 둔 사진에서 배워, 새로 찍은 사진이 어느 폴더에 갈지 제안합니다. 모습 · 찍은 곳 · 찍은 때가 닮은 폴더를 찾습니다.\n사진은 휴대폰 밖으로 나가지 않고, 옮긴 사진은 언제든 되돌릴 수 있습니다.", 13f, if (busy != null) ui.accent else ui.sub).apply { layoutParams = ui.lp(top = 8) })

        // ----- 제안 -----
        val sug = Sort.recent(this, 40, Sort.SUGGEST)
        if (sug.isNotEmpty()) {
            val total = Sort.count(this, Sort.SUGGEST)
            body.addView(head("제안 ${total}장 — 누르면 옮기거나 다른 폴더를 고름"))
            body.addView(card(*(sug.map { e ->
                photoItem(e.uri, "→ " + Learn.leaf(e.dst), e.why + "  ·  " + e.name) { suggestDialog(e) } as View
            } + item("제안대로 모두 옮기기", "위 제안 ${total}장을 한 번에 옮깁니다 (옮긴 뒤에도 하나씩 되돌릴 수 있음)", ui.accent) {
                if (!Sort.allowed()) askAllFiles() else work("옮기는 중…") {
                    var ok = 0; var bad = 0
                    for (e in Sort.recent(this, 1000, Sort.SUGGEST)) if (Sort.accept(this, e) == null) ok++ else bad++
                    BackupSchedule.soon(this, 5_000)
                    "옮김 ${ok}장" + if (bad > 0) " · 못 옮김 ${bad}장" else ""
                }
            }).toTypedArray()))
        }

        // ----- 새 폴더 제안 -----
        if (ideas.isNotEmpty()) {
            body.addView(head("새 폴더 제안 — 어느 폴더와도 안 닮았지만 한데 묶이는 사진"))
            body.addView(card(*ideas.take(10).map { g ->
                val day = SimpleDateFormat("yyyy년 M월 d일", Locale.KOREA)
                val span = day.format(Date(g.from)) + if (day.format(Date(g.from)) != day.format(Date(g.to))) " ~ " + SimpleDateFormat("M월 d일", Locale.KOREA).format(Date(g.to)) else ""
                photoItem(g.entries.first().uri, "새 폴더?  ${g.entries.size}장", span + "  ·  " + g.why) { ideaDialog(g) }
            }.toTypedArray()))
        }

        // ----- 켜기 -----
        body.addView(head("켜기"))
        val kids = arrayListOf<View>(
            item(if (on) "자동 정리: 켜짐" else "자동 정리: 꺼짐",
                if (on) "켠 때(" + SimpleDateFormat("M월 d일 HH:mm", Locale.KOREA).format(Date(st.since)) + ") 뒤에 찍은 사진만 봅니다. 예전 사진은 건드리지 않습니다 — 누르면 끔"
                else "누르면 켬 — 지금부터 찍는 사진만 봅니다 (예전 사진은 그대로)", if (on) ui.accent else ui.text) { turn(!on) },
            item("'모든 파일 접근' 권한: " + if (Sort.allowed()) "허용됨" else "아직 없음",
                "사진을 옮길 때 필요합니다 (제안을 보기만 할 때는 없어도 됨) — 누르면 설정 화면", if (Sort.allowed()) ui.text else ui.sub) { askAllFiles() },
        )
        if (on) kids += item("지금 정리", (st.lastMsg.ifEmpty { "아직 돈 적 없음" }) + (if (st.lastRun > 0) "  (" + time(st.lastRun) + ")" else "") + " — 누르면 기다리지 않고 바로 한 번 봄") {
            work("새 사진을 보는 중…") { Sort.run(this, force = true, onLearn = ::learning).msg }
        }
        if (folders.isNotEmpty() && unseen != 0) kids += item("예전 사진에도 적용",
            (if (unseen > 0) "카메라 폴더에 아직 보지 않은 사진 ${"%,d".format(unseen)}장" else "카메라 폴더에 쌓여 있는 예전 사진") + "을 살펴 폴더를 제안합니다. 옮기지는 않고 제안만 합니다 (한 번에 새것부터 2,000장, 화면을 닫으면 멈춤)") {
            if (!canRead()) askRead() else work("예전 사진을 살펴보는 중…") { Sort.run(this, { quit }, force = true, onLearn = ::learning, old = true, onLook = ::looking).msg }
        }
        body.addView(card(*kids.toTypedArray()))

        // ----- 배울 폴더 -----
        body.addView(head("배울 폴더 — 여기 든 사진과 닮은 새 사진을 이 폴더로"))
        if (!canRead()) body.addView(card(item("사진 읽기 권한이 필요합니다", "누르면 권한을 묻습니다", ui.red) { askRead() }))
        else {
            val learned = Sort.learned(this)
            val all = Sort.phoneFolders(this)
            val rows = all.map { (rel, n) ->
                val picked = rel in folders
                val l = learned[rel] ?: 0
                item((if (picked) "✓  " else "     ") + rel.trimEnd('/').removePrefix("DCIM/"),
                    "사진 ${n}장" + (if (picked) (if (l > 0) " · 본보기 ${l}장" else " · 아직 배우지 않음") + (if (n < 3) " · 3장은 있어야 짐작함" else "") else ""), if (picked) ui.text else ui.sub) {
                    st.folders = if (picked) folders - rel else folders + rel
                    if (st.folders.isEmpty() && st.on) { st.on = false; SortSchedule.schedule(this); toast("배울 폴더가 없어 자동 정리를 껐습니다") }
                    build()
                }
            }
            val gone = (folders - all.map { it.first }.toSet()).map { rel -> item("✓  " + rel.trimEnd('/'), "지금은 사진이 없는 폴더 — 누르면 뺌", ui.sub) { st.folders = folders - rel; build() } }
            body.addView(card(*(rows + gone + item("새 폴더 만들기", "이름을 정하면 DCIM 아래에 만들고 배울 폴더에 넣습니다. 갤러리에서 사진을 3장 넘게 넣으면 그때부터 짐작합니다", ui.accent) { newFolder() }).toTypedArray()))
        }

        // ----- 옮기는 방식 -----
        body.addView(head("옮기는 방식"))
        val levels = arrayOf("까다롭게 — 많이 닮았을 때만", "보통 (기본)", "넉넉하게 — 더 많이 제안하지만 더 자주 틀림")
        body.addView(card(
            item("확실한 사진: " + if (st.auto) "묻지 않고 옮김" else "제안만 (기본)",
                if (st.auto) "아주 닮았고 다른 폴더와 헷갈리지 않는 사진은 바로 옮기고, 나머지는 제안으로 둡니다 — 누르면 '제안만'으로"
                else "모든 사진을 제안으로만 두고 내가 눌러서 옮깁니다. 제안이 잘 맞는 것을 본 뒤에 바꾸기를 권합니다 — 누르면 '묻지 않고 옮김'으로") {
                if (!st.auto && !Sort.allowed()) { askAllFiles(); return@item }
                st.auto = !st.auto; build()
            },
            item("얼마나 닮아야 제안할지", levels[st.level] + " — 닮은 폴더가 없으면 카메라 폴더에 그대로 둡니다") {
                AlertDialog.Builder(this).setTitle("얼마나 닮아야 제안할지").setSingleChoiceItems(levels, st.level) { d, i -> st.level = i; d.dismiss(); build() }.show()
            },
            Backup.Settings(this).let { bk -> item("서버에서도 따라 옮기기: " + if (bk.followMoves) "켜짐 (기본)" else "꺼짐",
                "휴대폰에서 사진을 다른 폴더로 옮기면, 이미 백업된 서버의 사진도 같은 폴더로 옮깁니다 (다시 올리지 않음, 기기 폴더 아래 것만). 갤러리에서 직접 옮긴 사진에도 적용되고, 다음 백업 때 맞춥니다 — 누르면 바꿈") { bk.followMoves = !bk.followMoves; build() } },
            item("미리 보기", "카메라 폴더의 최근 사진 20장을 옮기지 않고, 어느 폴더로 짐작하는지와 점수를 보여 줍니다 (켜기 전에 얼마나 맞는지 보기)") { preview() },
        ))

        // ----- 옮긴 사진 -----
        val moved = Sort.recent(this, 30, Sort.MOVED)
        if (moved.isNotEmpty()) {
            body.addView(head("최근에 옮긴 사진 (모두 ${Sort.count(this, Sort.MOVED)}장) — 누르면 되돌리기"))
            body.addView(card(*moved.map { e ->
                item(e.name, "→ " + e.dst.trimEnd('/') + "  ·  " + time(e.at) + "  ·  " + e.why) {
                    AlertDialog.Builder(this).setTitle("되돌릴까요?").setMessage("${e.name}\n${e.dst.trimEnd('/')} → ${e.src.trimEnd('/')}\n\n되돌린 사진은 다시 제안하지 않습니다.")
                        .setPositiveButton("되돌리기") { _, _ -> work("되돌리는 중…") { Sort.undo(this, e) ?: "되돌렸습니다" } }
                        .setNegativeButton("그만", null).show()
                }
            }.toTypedArray()))
        }
        val failed = Sort.recent(this, 5, Sort.FAILED)
        if (failed.isNotEmpty()) {
            body.addView(head("옮기지 못한 사진"))
            body.addView(card(*failed.map { e -> item(e.name, "→ " + e.dst.trimEnd('/') + " — " + e.err, ui.red) {} }.toTypedArray()))
        }
    }

    /** 제안 하나: 제안대로 옮기기 · 다른 폴더 고르기 · 그대로 두기 */
    private fun suggestDialog(e: Sort.Entry) {
        fun go(to: String) { if (!Sort.allowed()) askAllFiles() else work("옮기는 중…") { (Sort.accept(this, e, to) ?: "옮겼습니다: ${Learn.leaf(to)}").also { BackupSchedule.soon(this, 5_000) } } }
        AlertDialog.Builder(this).setTitle(e.name).setMessage("${Learn.leaf(e.dst)} 폴더 같습니다 (${e.why})")
            .setPositiveButton("${Learn.leaf(e.dst)}(으)로 옮기기") { _, _ -> go(e.dst) }
            .setNeutralButton("다른 폴더…") { _, _ ->
                val fs = st.folders.sortedBy { it.lowercase() }
                AlertDialog.Builder(this).setTitle("어느 폴더로?").setItems(fs.map { Learn.leaf(it) }.toTypedArray()) { _, i -> go(fs[i]) }.show()
            }
            .setNegativeButton("그대로 두기") { _, _ -> Sort.dismiss(this, e); build() }.show()
    }

    /** 새 폴더 제안 하나: 이름을 정해 만들고 옮기기 · 제안 안 함 */
    private fun ideaDialog(g: Sort.Idea) {
        val e = ui.input("폴더 이름", SimpleDateFormat("yyyyMMdd", Locale.KOREA).format(Date(g.from)) + " ")
        AlertDialog.Builder(this).setTitle("새 폴더로 묶기 (${g.entries.size}장)")
            .setMessage(g.entries.take(4).joinToString(", ") { it.name } + (if (g.entries.size > 4) " …" else "") + "\n\nDCIM 아래에 폴더를 만들어 옮기고, 앞으로 이 폴더도 배웁니다.")
            .setView(ui.col(e).apply { setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0) })
            .setPositiveButton("만들고 옮기기") { _, _ ->
                val f = Learn.clean(e.text.toString())
                if (f.isEmpty()) toast("폴더 이름을 적어 주세요") else if (!Sort.allowed()) askAllFiles()
                else work("옮기는 중…") { val (ok, bad) = Sort.makeFolder(this, g, f); BackupSchedule.soon(this, 5_000); "$f 폴더로 옮김 ${ok}장" + if (bad > 0) " · 못 옮김 ${bad}장" else "" }
            }
            .setNeutralButton("제안 안 함") { _, _ -> Sort.dropIdea(this, g); ideas = ideas - g; build() }
            .setNegativeButton("그만", null).show()
    }

    private fun newFolder() {
        val e = ui.input("폴더 이름")
        AlertDialog.Builder(this).setTitle("새 폴더").setMessage("DCIM 아래에 만듭니다 (갤러리에 앨범으로 보임)")
            .setView(ui.col(e).apply { setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0) })
            .setPositiveButton("만들기") { _, _ ->
                val f = Learn.clean(e.text.toString())
                if (f.isEmpty()) toast("폴더 이름을 적어 주세요") else { st.folders = st.folders + "DCIM/$f/"; build() }
            }.setNegativeButton("그만", null).show()
    }

    private fun preview() {
        if (!canRead()) { askRead(); return }
        if (st.folders.isEmpty()) { toast("먼저 배울 폴더를 골라 주세요"); return }
        if (busy != null) { toast("하던 일이 끝난 뒤에 눌러 주세요"); return }
        busy = "최근 사진을 살펴보는 중…"; build()
        bg.execute {
            val r = try { Sort.preview(this, 20, ::learning) } catch (e: Throwable) { listOf("살펴보지 못했습니다" to (e.message ?: e.javaClass.simpleName)) }
            runOnUiThread {
                busy = null
                if (isFinishing) return@runOnUiThread
                build()
                val txt = if (r.isEmpty()) "카메라 폴더(DCIM/Camera)에 사진이 없습니다" else r.joinToString("\n\n") { it.first + "\n" + it.second }
                AlertDialog.Builder(this).setTitle("미리 보기 (옮기지 않음)").setMessage(txt).setPositiveButton("확인", null).show()
            }
        }
    }
}
