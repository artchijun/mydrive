package kr.artchijun.mydrive

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * 빠른 설정(알림 창을 내렸을 때의 타일) 'PC 에서 열기': 눌러서 'PC 에서 이 휴대폰 열기'를 켜고 끔.
 *   안드로이드 14 부터 타일에서 바로 앞쪽 서비스를 켤 수 없어, 보이지 않는 창(PhoneShareToggleActivity)을 잠깐 거침.
 */
class PhoneShareTile : TileService() {
    override fun onStartListening() { draw() }
    override fun onClick() {
        val i = Intent(this, PhoneShareToggleActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE))
        else @Suppress("DEPRECATION") startActivityAndCollapse(i)
    }
    private fun draw() {
        val t = qsTile ?: return
        t.state = if (PhoneShareService.running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = "PC 에서 열기"
        if (Build.VERSION.SDK_INT >= 29) t.subtitle = if (PhoneShareService.running) "켜짐" else "꺼짐"
        t.icon = Icon.createWithResource(this, R.drawable.ic_stat)
        t.updateTile()
    }
}

/** 보이지 않는 창: 'PC 에서 이 휴대폰 열기'를 켜고 끄고 바로 닫힘 (빠른 설정 타일 · 앱 아이콘 길게 누르기) */
class PhoneShareToggleActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val on = PhoneShareService.toggle(this)
        android.widget.Toast.makeText(this, if (on) "PC 에서 이 휴대폰 열기: 켜짐" else "PC 에서 이 휴대폰 열기: 꺼짐", android.widget.Toast.LENGTH_SHORT).show()
        PhoneShareService.refreshTile(this)
        finish()
    }
}
