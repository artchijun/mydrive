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
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/** 새 사진 자동 정리 설정: 켜기 · 권한 · 기준(종류 → 폴더) · 담을 곳 · 미리 보기 · 옮긴 사진 되돌리기. 항목마다 짧은 설명 */
class SortActivity : Activity() {
    override fun attachBaseContext(base: android.content.Context) { super.attachBaseContext(Ui.wrap(base)) }
    private lateinit var ui: Ui
    private lateinit var st: Sort.Settings
    private lateinit var body: LinearLayout
    private val bg = Executors.newSingleThreadExecutor()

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
    override fun onResume() { super.onResume(); build() }
    override fun onDestroy() { super.onDestroy(); bg.shutdownNow() }
    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) { super.onRequestPermissionsResult(code, perms, res); build() }

    private fun head(s: String) = ui.label(s, 13f, ui.accent, bold = true).apply { layoutParams = ui.lp(top = 20) }
    private fun card(vararg kids: View) = ui.col(*kids).apply { background = ui.round(ui.panel2, 12); setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(6)); layoutParams = ui.lp(top = 10) }
    private fun item(title: String, desc: String, color: Int = ui.text, onClick: () -> Unit) =
        ui.col(ui.label(title, 15f, color), ui.label(desc, 12.5f, ui.sub)).apply { setPadding(0, ui.dp(10), 0, ui.dp(10)); background = ui.press(null); setOnClickListener { onClick() } }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun canRead() = checkSelfPermission(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    private fun askRead() {
        val want = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.POST_NOTIFICATIONS) else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        requestPermissions(want, 8)
    }
    private fun askAllFiles() {
        if (Build.VERSION.SDK_INT < 30) { toast("안드로이드 11 이상에서만 됩니다"); return }
        AlertDialog.Builder(this).setTitle("'모든 파일 접근' 권한")
            .setMessage("카메라가 찍은 사진을 묻지 않고 다른 폴더로 옮기려면 이 권한이 필요합니다.\n\n다음 화면에서 Myphoto 를 '허용'으로 바꿔 주세요.\n\nMyphoto 는 이 권한으로 카메라 폴더의 새 사진을 옮기는 일만 합니다. 사진을 지우지 않습니다.")
            .setPositiveButton("설정 열기") { _, _ ->
                try { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))) }
                catch (e: Exception) { try { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } catch (e2: Exception) { toast("설정 화면을 열지 못했습니다") } }
            }.setNegativeButton("그만", null).show()
    }

    private fun turn(on: Boolean) {
        if (on) {
            if (st.rules.isEmpty()) { toast("먼저 아래 '기준'에서 옮길 종류를 하나 이상 켜 주세요"); return }
            if (!canRead()) { askRead(); return }
            if (!Sort.allowed()) { askAllFiles(); return }
            st.since = System.currentTimeMillis()   // 지금부터 찍는 사진만
        }
        st.on = on
        SortSchedule.schedule(this)
        build()
    }

    private fun build() {
        body.removeAllViews()
        val rules = st.rules
        val on = st.on
        body.addView(ui.label("카메라로 새로 찍은 사진을 휴대폰이 알아보고, 아래 기준대로 폴더에 나눠 담습니다. 갤러리에는 폴더마다 앨범으로 보입니다.\n사진은 휴대폰 밖으로 나가지 않고, 옮긴 사진은 언제든 되돌릴 수 있습니다.", 13f, ui.sub).apply { layoutParams = ui.lp(top = 8) })

        body.addView(head("켜기"))
        val kids = arrayListOf<View>(
            item(if (on) "자동 정리: 켜짐" else "자동 정리: 꺼짐",
                if (on) "켠 때(" + SimpleDateFormat("M월 d일 HH:mm", Locale.KOREA).format(Date(st.since)) + ") 뒤에 찍은 사진만 정리합니다. 예전 사진은 건드리지 않습니다 — 누르면 끔"
                else "누르면 켬 — 지금부터 찍는 사진만 정리합니다 (예전 사진은 그대로)", if (on) ui.accent else ui.text) { turn(!on) },
            item("'모든 파일 접근' 권한: " + if (Sort.allowed()) "허용됨" else "필요",
                "카메라가 찍은 사진을 묻지 않고 옮기려면 필요 — 누르면 설정 화면", if (Sort.allowed()) ui.text else ui.red) { askAllFiles() },
        )
        if (on) kids += item("지금 정리", (st.lastMsg.ifEmpty { "아직 돈 적 없음" }) + (if (st.lastRun > 0) "  (" + SimpleDateFormat("M/d HH:mm", Locale.KOREA).format(Date(st.lastRun)) + ")" else "") + " — 누르면 기다리지 않고 바로 한 번 정리") {
            toast("정리하는 중…")
            bg.execute { val r = Sort.run(this, force = true); runOnUiThread { if (!isFinishing) { toast(r.msg); build() } } }
        }
        body.addView(card(*kids.toTypedArray()))

        body.addView(head("기준 — 어떤 사진을 어느 폴더로"))
        body.addView(card(*SortRules.kinds.map { k ->
            val f = rules[k.id]
            item(if (f != null) "${Classify.name(k.id)}  →  $f 폴더" else "${Classify.name(k.id)}  —  옮기지 않음",
                k.desc + (if (f != null) " · " + SortRules.target(st.base, f).trimEnd('/') else ""), if (f != null) ui.text else ui.sub) { editRule(k, f) }
        }.toTypedArray()))

        body.addView(head("옮기는 방법"))
        val bases = listOf("DCIM/Camera" to "카메라 폴더 안 (DCIM/Camera/음식 …)", "Pictures/Myphoto" to "사진 폴더 (Pictures/Myphoto/음식 …)")
        val mins = listOf(1.0f to "확실할 때만 (기본)", 0.7f to "보통 — 더 많이 옮기지만 가끔 틀림")
        body.addView(card(
            item("담을 곳", (bases.firstOrNull { it.first == st.base }?.second ?: st.base) + " — 이 아래에 종류 폴더를 만듭니다. 카메라 폴더를 백업하고 있으면 옮긴 폴더도 자동으로 백업에 넣습니다") {
                AlertDialog.Builder(this).setTitle("담을 곳").setSingleChoiceItems(bases.map { it.second }.toTypedArray(), bases.indexOfFirst { it.first == st.base }) { d, i -> st.base = bases[i].first; d.dismiss(); build() }.show()
            },
            item("얼마나 확실할 때 옮길지", (mins.firstOrNull { it.first == st.min }?.second ?: mins[0].second) + " — 애매한 사진은 카메라 폴더에 그대로 둡니다") {
                AlertDialog.Builder(this).setTitle("얼마나 확실할 때 옮길지").setSingleChoiceItems(mins.map { it.second }.toTypedArray(), mins.indexOfFirst { it.first == st.min }.coerceAtLeast(0)) { d, i -> st.min = mins[i].first; d.dismiss(); build() }.show()
            },
            item("미리 보기", "카메라 폴더의 최근 사진 20장을 옮기지 않고, 어떤 종류로 보는지만 알려 줍니다 (켜기 전에 얼마나 맞는지 보기)") { preview() },
        ))

        val moved = Sort.recent(this, 30)
        body.addView(head("최근에 옮긴 사진" + if (moved.isEmpty()) "" else " (모두 ${Sort.count(this, Sort.MOVED)}장)"))
        if (moved.isEmpty()) body.addView(card(item("아직 없음", "옮긴 사진이 여기에 보입니다. 누르면 원래 자리로 되돌립니다") {}))
        else body.addView(card(*moved.map { e ->
            item(e.name, "→ " + e.dst.trimEnd('/') + "  ·  " + SimpleDateFormat("M/d HH:mm", Locale.KOREA).format(Date(e.at)) + " — 누르면 되돌리기") {
                AlertDialog.Builder(this).setTitle("되돌릴까요?").setMessage("${e.name}\n${e.dst.trimEnd('/')} → ${e.src.trimEnd('/')}\n\n되돌린 사진은 다시 자동으로 옮기지 않습니다.")
                    .setPositiveButton("되돌리기") { _, _ -> bg.execute { val err = Sort.undo(this, e); runOnUiThread { if (!isFinishing) { toast(err ?: "되돌렸습니다"); build() } } } }
                    .setNegativeButton("그만", null).show()
            }
        }.toTypedArray()))
        val failed = Sort.recent(this, 5, Sort.FAILED)
        if (failed.isNotEmpty()) {
            body.addView(head("옮기지 못한 사진"))
            body.addView(card(*failed.map { e -> item(e.name, "→ " + e.dst.trimEnd('/') + " — " + e.err, ui.red) {} }.toTypedArray()))
        }
    }

    /** 종류 하나의 기준: 폴더 이름을 정해 옮기기 / 옮기지 않기 */
    private fun editRule(k: SortRules.Kind, cur: String?) {
        val e = ui.input("폴더 이름", cur ?: k.folder)
        fun save(folder: String?) {
            val m = LinkedHashMap(st.rules)
            if (folder == null) m.remove(k.id) else m[k.id] = folder
            st.rules = m
            if (m.isEmpty() && st.on) { st.on = false; SortSchedule.schedule(this); toast("켜 둔 기준이 없어 자동 정리를 껐습니다") }
            build()
        }
        AlertDialog.Builder(this).setTitle(Classify.name(k.id)).setMessage(k.desc + "\n\n이 종류의 새 사진을 담을 폴더 이름:")
            .setView(ui.col(e).apply { setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0) })
            .setPositiveButton("이 폴더로 옮기기") { _, _ ->
                val f = SortRules.clean(e.text.toString())
                if (f.isEmpty()) toast("폴더 이름을 적어 주세요") else save(f)
            }
            .setNeutralButton("옮기지 않기") { _, _ -> save(null) }
            .setNegativeButton("그만", null).show()
    }

    private fun preview() {
        if (!canRead()) { askRead(); return }
        toast("최근 사진을 살펴보는 중…")
        bg.execute {
            val r = try { Sort.preview(this, 20) } catch (e: Throwable) { listOf("살펴보지 못했습니다" to (e.message ?: e.javaClass.simpleName)) }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                val txt = if (r.isEmpty()) "카메라 폴더(DCIM/Camera)에 사진이 없습니다" else r.joinToString("\n") { it.first + "\n    " + it.second }
                AlertDialog.Builder(this).setTitle("미리 보기 (옮기지 않음)").setMessage(txt).setPositiveButton("확인", null).show()
            }
        }
    }
}
