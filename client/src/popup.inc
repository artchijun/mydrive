// popup.inc — SynoWatch 와 같은 디자인의 트레이 창 (현황 · 요약 · 기록), 트레이 아이콘, 막힘 알림
//   app.cpp 안에 포함됨 (g_cfg, g_engines, Fmt 등을 그대로 씀)
#include "ui.h"
using ui::Rect; using ui::Color; using ui::Hex; using ui::TextOpt; using ui::Alpha;
namespace col = ui::col;

// ---------- 활동 분류 ----------
enum Cat { C_UP, C_DOWN, C_MOVE, C_DEL, C_CONFLICT, C_ERR, C_WAIT, C_RESUME, C_HELD, C_INFO, C_CLOUD };
static int Classify(const std::wstring& k) {
    if (k.find(L"실패") != std::wstring::npos) return C_ERR;
    if (k.rfind(L"☁", 0) == 0 || k.rfind(L"📌", 0) == 0) return C_CLOUD;   // 온라인 전용으로 둠 / 공간 확보 / 항상 둘 폴더
    if (k.find(L"충돌") != std::wstring::npos) return C_CONFLICT;
    if (k.find(L"이름 바꿈") != std::wstring::npos) return C_MOVE;
    if (k.rfind(L"↑", 0) == 0) return C_UP;
    if (k.rfind(L"↓", 0) == 0) return C_DOWN;
    if (k.rfind(L"✕", 0) == 0) return C_DEL;
    if (k.find(L"기다림") != std::wstring::npos || k.find(L"보류") != std::wstring::npos) return k.find(L"대량") != std::wstring::npos ? C_HELD : C_WAIT;
    if (k.find(L"이어서") != std::wstring::npos) return C_RESUME;
    return C_INFO;
}
static wchar_t CatGlyph(int c) {
    switch (c) {
    case C_UP: return 0xE898; case C_DOWN: return 0xE896; case C_MOVE: return 0xE8DE; case C_DEL: return 0xE74D;
    case C_CONFLICT: return 0xE7BA; case C_ERR: return 0xEA39; case C_WAIT: return 0xE916; case C_RESUME: return 0xE768;
    case C_HELD: return 0xE769; case C_CLOUD: return 0xE753;
    }
    return 0xE946;
}
static Color CatColor(int c) {
    switch (c) {
    case C_UP: return col::Up(); case C_DOWN: return col::Green(); case C_MOVE: return col::Sub(); case C_DEL: return Hex(0xFFE58A8F);
    case C_CONFLICT: return col::Orange(); case C_ERR: return col::Red(); case C_WAIT: return col::Purple(); case C_RESUME: return col::Green();
    case C_HELD: return col::Orange(); case C_CLOUD: return Hex(0xFF7FB2E5);
    }
    return col::Muted();
}
static const wchar_t* CatName(int c) {
    static const wchar_t* n[] = {L"올림 (PC → NAS)", L"받음 (NAS → PC)", L"이름 바꿈·옮김", L"휴지통으로", L"충돌 — 둘 다 남김", L"오류", L"다른 프로그램이 쓰는 중이라 기다림", L"이어서 진행", L"대량 삭제 보류", L"알림", L"온라인 전용 (열 때 받음)"};
    return n[c];
}
static int64_t TsOf(const std::wstring& s) {   // "YYYY-MM-DD HH:MM:SS" → 초
    SYSTEMTIME st{}; if (swscanf(s.c_str(), L"%hu-%hu-%hu %hu:%hu:%hu", &st.wYear, &st.wMonth, &st.wDay, &st.wHour, &st.wMinute, &st.wSecond) != 6) return 0;
    FILETIME ft; SystemTimeToFileTime(&st, &ft);
    return (int64_t)((((uint64_t)ft.dwHighDateTime << 32) | ft.dwLowDateTime) / 10000000ULL);
}
static int64_t NowTs() { SYSTEMTIME st; GetLocalTime(&st); FILETIME ft; SystemTimeToFileTime(&st, &ft); return (int64_t)((((uint64_t)ft.dwHighDateTime << 32) | ft.dwLowDateTime) / 10000000ULL); }
static std::wstring NowStamp() {
    SYSTEMTIME st; GetLocalTime(&st);
    return Fmt(L"%04d-%02d-%02d %02d:%02d:%02d", st.wYear, st.wMonth, st.wDay, st.wHour, st.wMinute, st.wSecond);
}

// ---------- 활동 기록 (최근 작업) ----------
static FILE* g_actFile;
static std::wstring ActPath() { return g_dataDir + L"\\activity.log"; }
static std::wstring NiceExtra(const std::wstring& x) {
    // "209715200 B" → "200 MB"
    if (x.size() > 2 && x.compare(x.size() - 2, 2, L" B") == 0) {
        wchar_t* end = nullptr; double v = wcstod(x.c_str(), &end);
        if (end && *end == L' ') {
            const wchar_t* u[] = {L"B", L"KB", L"MB", L"GB", L"TB"}; int i = 0;
            while (v >= 1024 && i < 4) { v /= 1024; i++; }
            return i == 0 ? Fmt(L"%.0f B", v) : Fmt(v < 10 ? L"%.1f %s" : L"%.0f %s", v, u[i]);
        }
    }
    return x;
}
static std::wstring SizeText(int64_t b) {
    const wchar_t* u[] = {L"B", L"KB", L"MB", L"GB", L"TB"}; double v = (double)b; int i = 0;
    while (v >= 1024 && i < 4) { v /= 1024; i++; }
    return i == 0 ? Fmt(L"%.0f B", v) : Fmt(v < 10 ? L"%.1f %s" : L"%.0f %s", v, u[i]);
}
static std::wstring ShortTime(const std::wstring& full) {
    if (full.size() < 19) return full;
    SYSTEMTIME st; GetLocalTime(&st);
    wchar_t today[16]; swprintf(today, 16, L"%04d-%02d-%02d", st.wYear, st.wMonth, st.wDay);
    return full.compare(0, 10, today) == 0 ? full.substr(11, 8) : full.substr(5, 11);
}
static void SplitTabs(const std::wstring& w, std::vector<std::wstring>& c, size_t n) {
    size_t i = 0;
    while (c.size() + 1 < n) { size_t j = w.find(L'\t', i); if (j == std::wstring::npos) break; c.push_back(w.substr(i, j - i)); i = j + 1; }
    c.push_back(w.substr(i));
}
static std::vector<std::string> ReadLines(const std::wstring& path) {
    std::vector<std::string> lines;
    FILE* f = _wfopen(path.c_str(), L"rb");
    if (!f) return lines;
    std::string s; char b[65536]; size_t n;
    while ((n = fread(b, 1, sizeof b, f)) > 0) s.append(b, n);
    fclose(f);
    size_t i = 0;
    while (i < s.size()) { size_t j = s.find('\n', i); if (j == std::string::npos) j = s.size(); if (j > i) lines.push_back(s.substr(i, j - i)); i = j + 1; }
    return lines;
}
static void Popup_Invalidate();

static std::deque<std::pair<int64_t, int>> g_minute;   // (시각, 종류) 최근 1분
static std::wstring g_lastFile, g_lastConn;   // 마지막으로 처리한 파일
static size_t g_actLines = 0;   // activity.log 줄 수 (대략)
// 요약(최대 6시간)에 쓰도록 넉넉히 두되, 너무 커지면 최근 것만 남김 — 시작할 때와 켜져 있는 동안 모두
static void TrimActivity(std::vector<std::string>& lines) {
    if (lines.size() > 60000) {
        lines.erase(lines.begin(), lines.end() - 30000);
        FILE* w = _wfopen(ActPath().c_str(), L"wb");
        if (w) { for (auto& l : lines) { fputs(l.c_str(), w); fputc('\n', w); } fclose(w); }
    }
    g_actLines = lines.size();
}
static void LoadActivity() {
    auto lines = ReadLines(ActPath());
    TrimActivity(lines);
    size_t from = lines.size() > MAX_EVENTS ? lines.size() - MAX_EVENTS : 0;
    for (size_t k = lines.size(); k-- > from;) {
        std::vector<std::wstring> c; SplitTabs(W(lines[k]), c, 5);
        if (c.size() < 5) continue;
        EvRow r{c[0], c[1], c[2], c[3], c[4]};
        r.ts = TsOf(r.time); r.cat = Classify(r.kind);
        g_events.push_back(std::move(r));
    }
    for (auto& e : g_events) if (e.cat == C_UP || e.cat == C_DOWN || e.cat == C_MOVE) { g_lastFile = e.path; g_lastConn = e.conn; break; }
    for (auto it = g_events.rbegin(); it != g_events.rend(); ++it) if (it->ts >= NowTs() - 61) g_minute.push_back({it->ts, it->cat});
    g_actFile = _wfopen(ActPath().c_str(), L"ab");
}
static void AddEvent(EvRow* r, bool flush = true) {
    r->extra = NiceExtra(r->extra);
    r->ts = TsOf(r->time); r->cat = Classify(r->kind);
    if (g_actFile) {
        std::string line = U(r->time + L"\t" + r->conn + L"\t" + r->kind + L"\t" + r->path + L"\t" + r->extra) + "\n";
        fputs(line.c_str(), g_actFile); if (flush) fflush(g_actFile);
        g_actLines++;
    }
    if (r->cat == C_UP || r->cat == C_DOWN || r->cat == C_MOVE) { g_lastFile = r->path; g_lastConn = r->conn; }
    g_minute.push_back({r->ts, r->cat});   // 1분 수는 목록 길이 제한과 따로 셈
    while (!g_minute.empty() && g_minute.front().first < r->ts - 61) g_minute.pop_front();
    g_events.push_front(std::move(*r));
    while (g_events.size() > MAX_EVENTS) g_events.pop_back();
    if (flush) Popup_Invalidate();
}
// 엔진이 모아 둔 기록을 한 번에 처리 (한 번에 최대 5000건 — 더 있으면 다음 차례에, 그 사이 창은 계속 반응)
static void DrainEvents() {
    std::vector<EvRow> batch;
    {
        std::lock_guard<std::mutex> g(g_evMu);
        size_t n = std::min<size_t>(g_evPending.size(), 5000);
        batch.assign(std::make_move_iterator(g_evPending.begin()), std::make_move_iterator(g_evPending.begin() + n));
        g_evPending.erase(g_evPending.begin(), g_evPending.begin() + n);
        g_evPosted = !g_evPending.empty() && PostMessageW(g_main, WM_APP_EVENT, 0, 0) != FALSE;
    }
    for (auto& r : batch) AddEvent(&r, false);
    if (g_actFile) fflush(g_actFile);
    if (g_actFile && g_actLines > 60000) {   // 오래 켜 두면 끝없이 커지지 않게 (요약 계산이 파일 전체를 읽음)
        fclose(g_actFile);
        auto lines = ReadLines(ActPath());
        TrimActivity(lines);
        g_actFile = _wfopen(ActPath().c_str(), L"ab");
    }
    if (!batch.empty()) Popup_Invalidate();
}

static std::wstring LocalPathOf(const std::wstring& conn, const std::wstring& rel) {
    for (auto& c : g_cfg.conns) if (W(c.name) == conn) {
        std::wstring p = c.local;
        if (!rel.empty()) { p += L"\\"; for (wchar_t ch : rel) p += ch == L'/' ? L'\\' : ch; }
        return p;
    }
    return L"";
}
// 탐색기에서 파일을 선택해 보여 줌 (없으면 있는 가장 가까운 상위 폴더를 엶)
static void RevealInExplorer(std::wstring p) {
    while (!p.empty() && GetFileAttributesW(p.c_str()) == INVALID_FILE_ATTRIBUTES) {
        size_t s = p.find_last_of(L'\\'); if (s == std::wstring::npos) return; p.resize(s);
    }
    if (p.empty()) return;
    PIDLIST_ABSOLUTE pidl = nullptr;
    if (SUCCEEDED(SHParseDisplayName(p.c_str(), nullptr, &pidl, 0, nullptr))) {
        SHOpenFolderAndSelectItems(pidl, 0, nullptr, 0);
        CoTaskMemFree(pidl);
    }
}
static void CopyText(const std::wstring& s) {
    if (!OpenClipboard(g_main)) return;
    EmptyClipboard();
    HGLOBAL h = GlobalAlloc(GMEM_MOVEABLE, (s.size() + 1) * 2);
    if (h) { memcpy(GlobalLock(h), s.c_str(), (s.size() + 1) * 2); GlobalUnlock(h); SetClipboardData(CF_UNICODETEXT, h); }
    CloseClipboard();
}

// ---------- 알림 기록 (기록 탭): 막힘·풀림·보류·멈춤·연결·설정 등 ----------
enum AlertKind { A_STUCK, A_RESOLVED, A_HELD, A_CONFIRM, A_PAUSE, A_RESUME, A_CONFLICT, A_ERROR, A_NET, A_NETOK, A_START, A_SETTINGS, A_KILL };
struct Alert { std::wstring time; int kind; std::wstring msg, path; };
static std::deque<Alert> g_alerts;   // 최근 것이 앞
static std::wstring AlertPath() { return g_dataDir + L"\\alerts.log"; }
static int AlertGroup(int k) {   // 거르기: 1 막힘·오류 / 2 삭제·충돌 / 3 그 밖
    if (k == A_STUCK || k == A_RESOLVED || k == A_ERROR || k == A_NET || k == A_NETOK || k == A_KILL) return 1;
    if (k == A_HELD || k == A_CONFIRM || k == A_CONFLICT) return 2;
    return 3;
}
static wchar_t AlertGlyph(int k) {
    switch (k) {
    case A_STUCK: return 0xE7BA; case A_RESOLVED: return 0xE73E; case A_HELD: return 0xE769; case A_CONFIRM: return 0xE74D;
    case A_PAUSE: return 0xE769; case A_RESUME: return 0xE768; case A_CONFLICT: return 0xE8C8; case A_ERROR: return 0xEA39;
    case A_NET: return 0xE871; case A_NETOK: return 0xE839; case A_START: return 0xE7E8; case A_SETTINGS: return 0xE713; case A_KILL: return 0xE711;
    }
    return 0xE946;
}
static Color AlertColor(int k) {
    switch (k) {
    case A_STUCK: case A_ERROR: case A_KILL: return col::Red();
    case A_RESOLVED: case A_RESUME: case A_NETOK: return col::Green();
    case A_HELD: case A_NET: case A_CONFLICT: return col::Orange();
    case A_PAUSE: return col::Hold();
    }
    return col::Muted();
}
static void AddAlert(int kind, const std::wstring& msg, const std::wstring& path = L"") {
    Alert a{NowStamp(), kind, msg, path};
    FILE* f = _wfopen(AlertPath().c_str(), L"ab");
    if (f) { std::string l = U(a.time + L"\t" + std::to_wstring(kind) + L"\t" + msg + L"\t" + path) + "\n"; fputs(l.c_str(), f); fclose(f); }
    g_alerts.push_front(a);
    while (g_alerts.size() > 500) g_alerts.pop_back();
    Popup_Invalidate();
}
static void LoadAlerts() {
    auto lines = ReadLines(AlertPath());
    if (lines.size() > 3000) {
        lines.erase(lines.begin(), lines.end() - 1000);
        FILE* w = _wfopen(AlertPath().c_str(), L"wb");
        if (w) { for (auto& l : lines) { fputs(l.c_str(), w); fputc('\n', w); } fclose(w); }
    }
    for (size_t k = lines.size(); k-- > 0 && g_alerts.size() < 500;) {
        std::vector<std::wstring> c; SplitTabs(W(lines[k]), c, 4);
        if (c.size() < 4) continue;
        g_alerts.push_back({c[0], _wtoi(c[1].c_str()), c[2], c[3]});
    }
}

// ---------- 잠시 멈춤 ----------
static bool AnyPaused() { for (auto& e : g_engines) if (e->Paused()) return true; return false; }
static bool AllPaused() { if (g_engines.empty()) return false; for (auto& e : g_engines) if (!e->Paused()) return false; return true; }
// 작업 하나만 멈춤/다시 시작 ('다시 시작할 때까지'는 설정에 남겨 앱을 다시 켜도 유지)
// 설정에 남김: minutes > 0 이면 끝나는 시각, < 0 이면 '다시 시작할 때까지', 0 이면 지움
static void SetConnPause(Conn& c, int minutes) {
    c.paused = minutes < 0;
    c.pauseUntil = minutes > 0 ? NowEpochMs() + (int64_t)minutes * 60000 : 0;
}
static std::wstring MinText(int m);
static std::wstring ClockAfter(uint64_t ms);
static void PauseConn(int i, int minutes) {
    if (i < 0 || i >= (int)g_engines.size()) return;
    Engine& e = *g_engines[i];
    std::wstring nm = W(e.cfg().name);
    bool was = e.Paused();
    e.Pause(minutes);
    for (auto& c : g_cfg.conns) if (c.name == e.cfg().name) SetConnPause(c, minutes);
    SaveCfg();
    if (minutes > 0) AddAlert(A_PAUSE, L"'" + nm + L"' 작업만 " + MinText(minutes) + L" 동안 멈춤 (" + ClockAfter((uint64_t)minutes * 60000) + L"까지)", e.cfg().localRoot);
    else if (minutes < 0) AddAlert(A_PAUSE, L"'" + nm + L"' 작업만 다시 시작할 때까지 멈춤", e.cfg().localRoot);
    else if (was) AddAlert(A_RESUME, L"'" + nm + L"' 작업을 다시 시작함", e.cfg().localRoot);
}
static uint64_t PausedLeft() { uint64_t m = 0; for (auto& e : g_engines) m = std::max(m, e->PausedLeftMs()); return m; }
static bool AnyPausedForever() { for (auto& e : g_engines) if (e->PausedForever()) return true; return false; }
static std::wstring ClockAfter(uint64_t ms) {
    SYSTEMTIME st; GetLocalTime(&st); FILETIME ft; SystemTimeToFileTime(&st, &ft);
    uint64_t v = (((uint64_t)ft.dwHighDateTime << 32) | ft.dwLowDateTime) + ms * 10000ULL;
    ft.dwLowDateTime = (DWORD)v; ft.dwHighDateTime = (DWORD)(v >> 32); FileTimeToSystemTime(&ft, &st);
    return Fmt(L"%02d:%02d", st.wHour, st.wMinute);
}
static std::wstring MinText(int m) { return m % 60 == 0 ? Fmt(L"%d시간", m / 60) : Fmt(L"%d분", m); }
static void PauseAll(int minutes) {
    bool was = AnyPaused();
    for (auto& e : g_engines) e->Pause(minutes);
    for (auto& c : g_cfg.conns) if (!c.web) SetConnPause(c, minutes);   // 전체 멈춤·다시 시작이 작업별 멈춤보다 우선, 앱을 다시 켜도 유지
    SaveCfg();
    if (minutes > 0) AddAlert(A_PAUSE, MinText(minutes) + L" 동안 동기화를 멈춤 (" + ClockAfter((uint64_t)minutes * 60000) + L"까지)");
    else if (was) AddAlert(A_RESUME, L"동기화를 다시 시작함");
    Popup_Invalidate();
}
static void SyncNow() {
    if (AnyPaused()) PauseAll(0);
    for (auto& e : g_engines) { e->ClearCanceled(); e->RunNow(); }   // 'N시간마다'·'원할 때만' 작업도 지금
}
// 왼쪽 위 Mydrive 아이콘: NAS 다시 확인
//   NAS 서버는 바뀐 것을 실시간(inotify)으로 알지만, 폴더가 아주 많으면 일부 폴더는 감시하지 못해 15분마다 비교로만 알게 됨.
//   File Station·SMB 로 그런 폴더를 바꿨을 때 누르면 서버가 지금 전체를 비교하고, PC 앱은 곧바로 맞춤.
static HWND g_pop = nullptr;   // 이 창 (아래 그리기·누르기에서 씀)
static std::atomic<bool> g_rescanning{false};
static void RescanNow() {
    if (g_rescanning.exchange(true)) return;
    std::vector<std::string> roots;
    for (auto& e : g_engines) roots.push_back(e->cfg().name);
    for (auto& w : g_webdrives) roots.push_back(w->cfg().name);
    std::wstring server = ActiveServer(); std::string token = g_cfg.token;
    InvalidateRect(g_pop, nullptr, FALSE);
    std::thread([roots, server, token] {
        Http http(server, token);
        int changed = 0, fail = 0;
        for (auto& r : roots) {
            Resp res = http.Req(L"POST", "/v1/rescan", {{"root", r}}, nullptr, 300);
            json j = res.ok() ? json::parse(res.body, nullptr, false) : json();
            if (j.is_object()) changed += j.value("changed", 0); else fail++;
        }
        for (auto& e : g_engines) e->ResyncRemote();   // 서버 쪽을 다시 훑은 뒤, PC 가 들고 있는 NAS 목록도 통째로 새로 받음
        SYSTEMTIME st; GetLocalTime(&st);
        wchar_t t[32]; swprintf(t, 32, L"%04d-%02d-%02d %02d:%02d:%02d", st.wYear, st.wMonth, st.wDay, st.wHour, st.wMinute, st.wSecond);
        LOG("NAS 다시 확인 (아이콘): %d개 연결, %d개 바뀜, %d개 실패", (int)roots.size(), changed, fail);
        std::wstring extra = fail ? Fmt(L"%d개 연결은 확인 못 함 (서버가 0.6.4 보다 예전이거나 연결 안 됨)", fail) : changed ? Fmt(L"%d개 바뀐 것을 찾아 맞춤", changed) : L"바뀐 것 없음";
        {
            std::lock_guard<std::mutex> g(g_evMu);
            g_evPending.push_back(EvRow{t, L"NAS", L"🔄 NAS 다시 확인", L"", extra});
            if (!g_evPosted) g_evPosted = PostMessageW(g_main, WM_APP_EVENT, 0, 0) != FALSE;
        }
        g_rescanning = false;
        if (g_pop) InvalidateRect(g_pop, nullptr, FALSE);
    }).detach();
}

// ---------- 전체 상태 (트레이 색 · 상태 알약) ----------
enum TrayState { T_IDLE, T_SYNC, T_STUCK, T_NET, T_HOLD };
struct Overall {
    int state = T_IDLE; std::wstring text; Color color;
    int64_t pend = 0, held = 0, wait = 0, xfers = 0;
    std::vector<std::pair<int, StuckInfo>> stuck;   // (연결 번호, 막힌 파일)
    std::vector<std::pair<int, Transfer>> xf;
    std::vector<std::pair<int, Engine::HeldDir>> heldDirs;   // (연결 번호, 폴더) 많은 순 상위 3곳
    int heldGroups = 0;
    int64_t heldBytes = 0;                         // 보류 전체 크기 (안 보이는 묶음까지)
    int heldMoved = 0; std::wstring heldMovedTo;   // 보류 중 다른 동기화 작업으로 옮겨진 것으로 보이는 파일 수와 그 작업
    int64_t heldSince = 0;                         // 보류를 처음 알아챈 때 (ms)
    bool offline = false;
    bool settling = false;   // 방금 일이 끝남 (4초 동안 '동기화 중' 유지)
};
static uint64_t g_offlineSince = 0;
static bool g_heldDemo = GetEnvironmentVariableW(L"MYDRIVE_HELD_DEMO", nullptr, 0) > 0;
static Overall GetOverall() {
    Overall o;
    bool anyOffline = false, busy = false;
    for (int i = 0; i < (int)g_engines.size(); i++) {
        Engine& e = *g_engines[i];
        o.pend += e.stats.pending; o.held += e.stats.heldDeletes; o.wait += e.stats.waiting;
        if (!e.stats.online && !e.Paused()) anyOffline = true;
        if (e.busy || e.stats.pending > 0) busy = true;
        for (auto& s : e.StuckList()) o.stuck.push_back({i, s});
        for (auto& t : e.Transfers()) o.xf.push_back({i, t});
        if (e.stats.heldDeletes > 0) {
            int g = 0; for (auto& d : e.HeldDirs(&g)) { o.heldDirs.push_back({i, d}); o.heldBytes += d.bytes; } o.heldGroups += g;
            std::string to; int mv = e.HeldMoved(&to);
            if (mv > 0) { o.heldMoved += mv; if (o.heldMovedTo.empty()) o.heldMovedTo = W(to); }
            int64_t hs = e.HeldSinceMs(); if (hs && (!o.heldSince || hs < o.heldSince)) o.heldSince = hs;
        }
    }
    if (g_heldDemo && !g_engines.empty()) {   // 화면 시험용 (MYDRIVE_HELD_DEMO=1): 가짜 보류 — [이대로 처리]는 아무것도 하지 않음
        o.held = 577; o.heldMoved = 380; o.heldMovedTo = L"사진 보관";
        FILETIME nf; GetSystemTimeAsFileTime(&nf);
        o.heldSince = (int64_t)((((uint64_t)nf.dwHighDateTime << 32) | nf.dwLowDateTime) / 10000ULL) - 11644473600000LL - 3600000;
        Engine::HeldDir a; a.rel = "개인개발/20261114 Mydrive/_보관"; a.n = 128; a.files = 101; a.inBin = 101; a.lostOnPC = true; a.samples = {"a.txt"};
        Engine::HeldDir b; b.rel = "PHOTO/2025/여행"; b.n = 412; b.files = 412; b.moved = 380; b.movedTo = "사진 보관/2025/여행"; b.movedTos = {{"사진 보관/2025/여행", 300}, {"drive/04.PROJECT/2023.09 동대문도서관/D5", 80}}; b.movedSure = 300; b.lostOnPC = true;
        Engine::HeldDir c; c.rel = "WORKING/.20250524"; c.n = 37; c.files = 37; c.lostOnPC = false;
        o.heldDirs = {{0, b}, {0, a}, {0, c}}; o.heldGroups = 3;
    }
    std::sort(o.heldDirs.begin(), o.heldDirs.end(), [](const auto& a, const auto& b) { return a.second.n > b.second.n; });
    if (o.heldDirs.size() > 5) o.heldDirs.resize(5);
    o.xfers = (int64_t)o.xf.size();
    uint64_t now = GetTickCount64();
    if (anyOffline) { if (!g_offlineSince) g_offlineSince = now; } else g_offlineSince = 0;
    o.offline = g_offlineSince && now - g_offlineSince > 20000;   // 잠깐 끊긴 것은 넘김
    // 작은 파일이 잇따라 오가면 '동기화 중'↔'대기 중'이 초마다 깜박임 → 마지막 일이 끝나고 4초 동안은 '동기화 중'을 유지
    static uint64_t lastBusy = 0;
    if (busy || o.xfers) lastBusy = now;
    o.settling = !(busy || o.xfers) && lastBusy && now - lastBusy < 4000;
    if (g_engines.empty()) { o.state = T_NET; o.text = L"연결 없음"; o.color = col::Orange(); }
    else if (!o.stuck.empty() || o.held > 0) { o.state = T_STUCK; o.text = o.held > 0 && o.stuck.empty() ? L"확인 필요" : L"막힘"; o.color = col::Red(); }
    else if (AllPaused()) { o.state = T_HOLD; o.text = L"동기화 멈춤"; o.color = col::Hold(); }
    else if (o.offline) { o.state = T_NET; o.text = L"연결 안 됨"; o.color = col::Orange(); }
    else if (busy || o.xfers || o.settling) { o.state = T_SYNC; o.text = L"동기화 중"; o.color = col::Blue(); }
    else { o.state = T_IDLE; o.text = L"대기 중"; o.color = col::Green(); }
    return o;
}

// ---------- 트레이 아이콘 ----------
static HICON g_ico[5];
static int g_icoState = -1;
static NOTIFYICONDATAW g_nid{};
static void MakeTrayIcons() {
    int px = GetSystemMetricsForDpi(SM_CXSMICON, GetDpiForSystem());
    const uint32_t c[5] = {0xFF10B981, 0xFF3B82F6, 0xFFEF4444, 0xFFF59E0B, 0xFF8B5CF6};
    const wchar_t g[5] = {0xE73E, 0xE895, 0xE7BA, 0xE871, 0xE769};
    for (int i = 0; i < 5; i++) { if (g_ico[i]) DestroyIcon(g_ico[i]); g_ico[i] = ui::MakeStatusIcon(c[i], g[i], px); }
}
static void TrayAdd() {
    g_nid = {sizeof g_nid};
    g_nid.hWnd = g_main; g_nid.uID = 1;
    g_nid.uFlags = NIF_ICON | NIF_TIP | NIF_MESSAGE | NIF_SHOWTIP;
    g_nid.uCallbackMessage = WM_APP_TRAY;
    g_nid.hIcon = g_ico[g_icoState < 0 ? 0 : g_icoState];
    wcscpy_s(g_nid.szTip, L"Mydrive");
    Shell_NotifyIconW(NIM_ADD, &g_nid);
    g_nid.uVersion = NOTIFYICON_VERSION_4;
    Shell_NotifyIconW(NIM_SETVERSION, &g_nid);
}
static void TraySet(int state, std::wstring tip) {
    if (tip.size() > 63) tip = tip.substr(0, 62) + L"…";
    if (state == g_icoState && tip == g_nid.szTip) return;
    g_nid.uFlags = NIF_ICON | NIF_TIP | NIF_SHOWTIP;
    g_nid.hIcon = g_ico[state];
    wcsncpy_s(g_nid.szTip, tip.c_str(), _TRUNCATE);
    Shell_NotifyIconW(NIM_MODIFY, &g_nid);
    g_icoState = state;
}
static std::wstring g_balloonReveal;   // 알림을 누르면 탐색기에서 보여 줄 파일 (비면 창을 엶)
static std::string g_balloonPhone;     // 알림을 누르면 붙일 휴대폰 (휴대폰 알아보기)
static void TrayBalloon(const std::wstring& title, const std::wstring& text, DWORD icon, const std::wstring& reveal = L"") {
    g_balloonReveal = reveal; g_balloonPhone.clear();
    NOTIFYICONDATAW n = g_nid;
    n.uFlags = NIF_INFO;
    wcsncpy_s(n.szInfoTitle, title.c_str(), _TRUNCATE);
    wcsncpy_s(n.szInfo, text.c_str(), _TRUNCATE);
    n.dwInfoFlags = icon | NIIF_RESPECT_QUIET_TIME;
    Shell_NotifyIconW(NIM_MODIFY, &n);
}
static std::wstring Leaf(const std::wstring& p) { size_t s = p.find_last_of(L"/\\"); return s == std::wstring::npos ? p : p.substr(s + 1); }
static std::wstring ParentOf(const std::wstring& p) { size_t s = p.find_last_of(L"/\\"); return s == std::wstring::npos ? L"" : p.substr(0, s); }
static std::wstring ConnName(int i) { return i >= 0 && i < (int)g_engines.size() ? W(g_engines[i]->cfg().name) : L""; }

// ---------- 막힘 알림: 처음 막힐 때, 풀리지 않으면 10분마다, 풀리면 한 번 ----------
struct StuckMark { uint64_t alertedAt = 0; int n = 0; bool seen = true; std::wstring why; };
static std::map<std::wstring, StuckMark> g_stuckMarks;
static int64_t g_prevHeld = 0;
static bool g_hcDel[3] = {true, true, false};
static std::map<std::wstring, bool> g_lineDel;   // 묶음(연결|폴더|방향)마다 따로 고른 것 — 없으면 카드의 선택을 따름   // 삭제 보류 카드마다 지우기(true)/되살리기(false). 권장: 지움·옮김은 지우기, 원인 모름은 되살리기
static std::map<std::wstring, std::map<std::string, bool>> g_fileDel;   // 파일마다 따로 고른 것: [줄 키#카드] → (경로 → 지움?)
static std::wstring g_heldOpen;   // 펼친 줄 (줄 키#카드), 하나만
static bool g_prevOffline = false;
static void WatchAlerts(const Overall& o) {
    uint64_t now = GetTickCount64();
    for (auto& [k, m] : g_stuckMarks) m.seen = false;
    for (auto& [i, s] : o.stuck) {
        std::wstring key = ConnName(i) + L"|" + W(s.p);
        auto& m = g_stuckMarks[key];
        m.seen = true; m.why = W(s.why);
        if (!m.alertedAt || now - m.alertedAt >= 10 * 60000) {
            m.n++; m.alertedAt = now;
            uint64_t mins = (now - s.since) / 60000;
            std::wstring t = m.n == 1 ? L"동기화가 막혔습니다" : Fmt(L"아직 막혀 있습니다 (%d번째 알림)", m.n);
            std::wstring body = Leaf(W(s.p)) + L" — " + W(s.why) + Fmt(L" (%llu분째)", mins);
            TrayBalloon(L"Mydrive · " + t, body, NIIF_ERROR);
            AddAlert(A_STUCK, t + L": " + W(s.why), LocalPathOf(ConnName(i), W(s.p)));
        }
    }
    for (auto it = g_stuckMarks.begin(); it != g_stuckMarks.end();) {
        if (!it->second.seen) {
            std::wstring path = it->first.substr(it->first.find(L'|') + 1);
            TrayBalloon(L"Mydrive · 막힘이 풀렸습니다", Leaf(path) + L" — 이어서 맞췄습니다", NIIF_INFO);
            AddAlert(A_RESOLVED, L"막힘이 풀림", LocalPathOf(it->first.substr(0, it->first.find(L'|')), path));
            it = g_stuckMarks.erase(it);
        } else ++it;
    }
    if (o.held > 0 && g_prevHeld == 0) {
        TrayBalloon(L"Mydrive · 확인 필요", Fmt(L"한 번에 %lld개가 지워져서 삭제를 멈췄습니다. 창을 열어 확인하세요.", o.held), NIIF_WARNING);
        AddAlert(A_HELD, Fmt(L"한 번에 %lld개가 지워져서 삭제를 멈춤 — 확인을 기다림", o.held));
    }
    if (o.held > 0 && g_prevHeld == 0) { g_hcDel[0] = true; g_hcDel[1] = true; g_hcDel[2] = false; g_lineDel.clear(); g_fileDel.clear(); g_heldOpen.clear(); }   // 새 보류: 권장값으로
    g_prevHeld = o.held;
    // 충돌 사본: 기록에 하나씩 남기고, 알림은 1분에 한 번 (그사이 생긴 것은 모아서)
    static int s_cfPend = 0; static std::wstring s_cfFirst; static uint64_t s_cfAt = 0;
    for (size_t i = 0; i < g_engines.size(); i++) {
        for (auto& rel : g_engines[i]->TakeConflicts()) {
            std::wstring abs = LocalPathOf(ConnName((int)i), W(rel));
            AddAlert(A_CONFLICT, L"충돌 사본 — 두 곳에서 바뀌어 둘 다 남김: " + Leaf(W(rel)), abs);
            if (!s_cfPend++) s_cfFirst = abs;
        }
    }
    if (s_cfPend && (!s_cfAt || now - s_cfAt >= 60000)) {
        std::wstring body = s_cfPend == 1 ? Leaf(s_cfFirst) + L"\n원본과 사본을 둘 다 남겼습니다. 눌러서 위치 보기"
                                          : Fmt(L"%d개 — ", s_cfPend) + Leaf(s_cfFirst) + L" 등\n원본과 사본을 둘 다 남겼습니다. 눌러서 첫 파일 위치 보기 (전체는 기록 탭)";
        TrayBalloon(L"Mydrive · 충돌 사본이 생겼습니다", body, NIIF_WARNING, s_cfFirst);
        s_cfPend = 0; s_cfFirst.clear(); s_cfAt = now;
    }
    if (o.offline != g_prevOffline) {
        if (o.offline) { AddAlert(A_NET, L"NAS에 연결할 수 없음 — 다시 시도하는 중 (" + ServerHost() + L")"); }
        else AddAlert(A_NETOK, L"NAS에 다시 연결됨");
        g_prevOffline = o.offline;
    }
}

// ---------- 트레이 창 ----------
enum Hit {
    H_NONE = 0, H_SET = 1, H_HELP, H_PIN, H_CLOSE, H_TAB0, H_TAB1, H_TAB2, H_TAB3, H_SYNCNOW, H_P30, H_P60, H_P180, H_RESUME,
    H_NOWOPEN, H_NOWCOPY, H_CONFIRMDEL, H_SUMREF, H_LOGOPEN, H_LEGEND, H_RESTOREDEL, H_RESCAN, H_HELDLIST,
    H_HELDDIR = 90,        // + 0..2 (대량 삭제가 일어난 폴더)
    H_HELDDEL = 7700,      // + 0..4 (이 묶음만 [지우기])
    H_HELDRES = 7750,      // + 0..4 (이 묶음만 [되살리기])
    H_CONNPAUSE = 7800,    // + 연결 번호 (이 작업만 멈춤/다시 시작)
    H_HLINE = 9500,        // + 줄 (삭제 보류 카드의 줄 전부를 지움↔되살림)
    H_HEXP = 9520,         // + 줄 (▸ 파일 펼치기)
    H_HPAGE = 9540,        // +0 이전 8개, +1 다음 8개
    H_HFILE = 9600,        // (쓰지 않음 — 파일마다 단추는 뺌)
    H_HSUB = 9700,         // + 묶음*12 + 하위폴더*2 (+0 지우기, +1 되살리기)
    H_HELDMOVED = 7900,    // [옮긴 것으로 처리]
    H_HCARD = 7950,        // + 카드*2 (+0 지우기, +1 되살리기) — 원인별 카드에서 고르기
    H_HAPPLY = 7960,       // [이대로 처리]
    H_HALLDEL = 7970, H_HALLRES = 7971,   // 카드 전체 [전부 지우기] [전부 되살리기]
    H_BATBIN = 7980, H_BATLOG = 7981, H_BATX = 7982,   // 처리 결과 카드 [휴지통 열기] [기록 보기] [✕]
    H_CONNSYNC = 8000,     // + 연결 번호 (이 작업만 지금 동기화)
    H_SUMCHIP = 100,       // + 0..3
    H_LOGF = 120,          // + 0..3
    H_CONN = 200,          // + 연결 번호
    H_STUCKCOPY = 300, H_STUCKOPEN = 400, H_STUCKFIND = 500,   // + 막힌 항목 번호
    H_KILL = 600,          // + 막힌 항목*10 + 앱 번호
    H_RECENT = 1000,       // + 줄 번호 (최근 작업)
    H_RECENTCOPY = 3000,
    H_SUMROW = 5000,       // + 줄 번호 (요약 폴더)
    H_LOGROW = 6000,       // + 줄 번호 (기록)
    H_XFER = 7000,         // + 줄 번호 (지금 처리 중)
    H_XCANCEL = 7500,      // + 줄 번호 (지금 처리 중인 파일 취소)
    H_WEBTOG = 8100,       // + 웹드라이브 번호 ([연결] / [연결 끊기])
    H_WEBOPEN = 8200,      // + 웹드라이브 번호 (탐색기로 열기)
    H_WEBADD = 8300,       // 웹드라이브 추가 (설정)
    H_CLOUDADD = 8310,     // +0 구글 드라이브 · +1 원드라이브 추가
    H_LETTERX = 8350,      // 드라이브 문자 고르기 취소
    H_LETTER = 8400,       // + 문자 (A=0 … Z=25): 클라우드를 붙일 드라이브 문자
    H_WEBDEL = 8500,       // + 웹드라이브 번호 (구글 드라이브·원드라이브 빼기)
};
static HWND g_popTip;
static ui::Canvas g_cv;
static int g_tab = 0, g_sumMins = 60, g_logFilter = 0;
static bool g_pinned = false, g_legend = false;
static uint64_t g_hiddenAt = 0;
static float g_scrollRecent = 0, g_scrollLog = 0;
static Rect g_rcRecent, g_rcLog, g_rcHeader;
static std::wstring g_hoverTip;
// 막힌 항목의 잡고 있는 앱 (UI 스레드에서 몇 초마다 다시 찾음)
struct StuckView { int conn; StuckInfo s; std::wstring abs; std::vector<Holder> holders; };
static std::vector<StuckView> g_stuckView;
static uint64_t g_stuckViewAt = 0;
// 줄을 누르면 쓸 경로
static std::vector<std::wstring> g_recentPaths, g_sumPaths, g_logPaths, g_xferPaths;
static std::vector<std::pair<int, std::string>> g_xferRefs;   // 처리 중인 줄 → (연결 번호, NAS 경로)

static void Popup_Invalidate() { if (g_pop && IsWindowVisible(g_pop)) InvalidateRect(g_pop, nullptr, FALSE); }

// 버튼 그리기 (style: 0 보통 / 1 테두리 없음 / 2 고른 칩 / 3 빨강)
static void Btn(int id, Rect r, const std::wstring& text, wchar_t glyph = 0, const std::wstring& tip = L"", int style = 0, float fs = 12, int res = 0) {
    bool hot = g_cv.hover == id, down = g_cv.pressed == id && hot;
    Color bg = style == 1 ? col::White(0) : style == 2 ? Hex(0x2E5B9BFF) : style == 3 ? Hex(0x66E5484D) : col::White(0.086f);
    if (hot) bg = style == 3 ? Hex(0x99E5484D) : col::White(down ? 0.27f : 0.17f);
    g_cv.Fill(r, bg, 7);
    float tw = text.empty() ? 0 : g_cv.TextWidth(text, {fs});
    float gw = glyph ? fs + (text.empty() ? 0 : 6) : 0;
    float x = r.l + (r.w() - tw - gw) / 2;
    Color fg = style == 2 ? col::Text() : col::Text();
    if (res) { float m = (r.t + r.b) / 2, h = fs + 3; g_cv.ResIcon(res, {x - 1, m - h / 2, x - 1 + h, m + h / 2}); }   // 서비스 그림(색 그대로)
    else if (glyph) g_cv.Icon(glyph, {x, r.t, x + fs + 1, r.b}, fg, fs - 0.5f);
    if (!text.empty()) g_cv.Text(text, {x + gw, r.t, r.r, r.b}, fg, {fs});
    g_cv.AddHit(r, id, tip);
}
static float BtnW(const std::wstring& text, wchar_t glyph, float fs = 12, float pad = 11) {
    return (text.empty() ? 0 : g_cv.TextWidth(text, {fs})) + (glyph ? fs + (text.empty() ? 0 : 6) : 0) + pad * 2;
}
static void Card(Rect r, Color bg = col::White(0.07f), float radius = 9) { g_cv.Fill(r, bg, radius); }
static Rect Inset(Rect r, float a) { return r.inset(a, a); }

// 지금 하는 일 (동시에 처리 중인 파일마다 한 줄)
static const int kNowRows = 5;
static const float kNowRowH = 46;
static void DrawNow(Rect r, const Overall& o) {
    g_cv.Fill(r, col::Card(), 12);
    g_cv.Stroke(r, col::White(0.08f), 12);
    Rect in = r.inset(14, 12);
    Color c = o.color; Color tile = Alpha(c, 0.14f);
    wchar_t g = 0xE895; std::wstring label, where, extra;
    g_xferPaths.clear(); g_xferRefs.clear();
    std::vector<std::pair<int, Transfer>> xs = o.xf;   // 시작한 순서로 (줄이 뛰지 않게)
    std::sort(xs.begin(), xs.end(), [](auto& a, auto& b) { return a.second.startTick < b.second.startTick; });
    int ups = 0, downs = 0;
    for (auto& [i, t] : xs) (t.up ? ups : downs)++;
    if (o.state == T_HOLD) { g = 0xE769; label = L"동기화를 멈췄습니다"; where = AnyPausedForever() ? std::wstring(L"다시 시작할 때까지 멈춤 — [지금 동기화]로 다시 시작") : ClockAfter(PausedLeft()) + L"에 저절로 다시 시작"; }
    else if (o.offline) { g = 0xE871; label = L"NAS에 연결할 수 없습니다"; where = ServerHost() + L" — 다시 시도하는 중"; }
    else if (!xs.empty()) {
        g = (ups && downs) ? 0xE895 : ups ? 0xE898 : 0xE896; c = (ups && !downs) ? col::Up() : col::Green(); tile = Alpha(c, 0.14f);
        label = (ups && downs) ? Fmt(L"올리고 받는 중 · %d개 동시에", ups + downs) : ups ? Fmt(L"NAS로 올리는 중 · %d개 동시에", ups) : Fmt(L"NAS에서 받는 중 · %d개 동시에", downs);
        where = o.pend > 0 ? Fmt(L"남은 일 %lld개 · 작은 파일 8개, 큰 파일 2개씩 따로", o.pend) : L"작은 파일 8개, 큰 파일(8 MB 이상) 2개씩 따로 처리";
    } else if (o.pend > 0) { label = Fmt(L"맞추는 중 · %lld개 남음", o.pend); }
    else if (o.settling) { g = 0xE895; c = col::Blue(); tile = Alpha(c, 0.14f); label = L"맞추는 중"; where = L"이어서 오는 파일이 있는지 보는 중"; }
    else if (o.wait > 0) { g = 0xE916; c = col::Purple(); tile = Alpha(c, 0.14f); label = Fmt(L"다른 프로그램이 쓰는 파일 %lld개를 기다리는 중", o.wait); where = L"그 프로그램이 파일을 닫으면 바로 이어서 맞춥니다"; }
    else {
        g = 0xE73E; label = L"모두 맞춰져 있습니다";
        int sched = 0; for (auto& e : g_engines) if (e->cfg().everyHours != 0 || e->cfg().dailyAt >= 0) sched++;
        where = sched == 0 ? Fmt(L"연결 %d개 · 바뀌면 1~2초 안에 맞춥니다", (int)g_engines.size())
              : sched == (int)g_engines.size() ? Fmt(L"연결 %d개 · 정한 때에 맞춥니다 (지금 맞추려면 [지금 동기화])", (int)g_engines.size())
              : Fmt(L"연결 %d개 · 실시간 %d개는 바뀌면 바로, 나머지는 정한 때에", (int)g_engines.size(), (int)g_engines.size() - sched);
    }
    Rect ic{in.l, in.t, in.l + 42, in.t + 42};
    g_cv.Fill(ic, tile, 11); g_cv.Icon(g, ic, c, 18);
    float x = in.l + 55, y = in.t;
    g_cv.Text(label, {x, y, in.r, y + 18}, c, {13, DWRITE_FONT_WEIGHT_SEMI_BOLD}); y += 20;
    if (!where.empty()) { g_cv.Text(where, {x, y, in.r, y + 16}, col::Sub(), {11.5f}); y += 18; }
    y = std::max(y, in.t + 46) + 4;
    if (xs.empty()) return;
    // 지금 처리 중인 파일마다 한 줄 (막대 하나씩)
    g_cv.Line(in.l, y, in.r, y, col::White(0.09f)); y += 8;
    int shown = std::min<int>((int)xs.size(), kNowRows);
    uint64_t now = GetTickCount64();
    for (int k = 0; k < shown; k++) {
        auto& [ci, t] = xs[k];
        Color tc = t.up ? col::Up() : col::Green();
        std::wstring rel = W(t.p);
        size_t sl = rel.find_last_of(L'/');
        std::wstring leaf = sl == std::wstring::npos ? rel : rel.substr(sl + 1);
        std::wstring dir = ParentOf(LocalPathOf(ConnName(ci), rel));   // 실제 폴더 경로 (C:\...)
        float f = t.total > 0 ? std::min(1.f, (float)t.done / (float)t.total) : 0.f;
        double secs = (now - t.startTick) / 1000.0;
        std::wstring right = Fmt(L"%d%%", (int)(f * 100));
        if (secs > 0.5 && t.done > 0) right = SizeText((int64_t)(t.done / secs)) + L"/s · " + right;
        float rw = g_cv.TextWidth(right, {11});
        const float cb = 26;   // [취소] 단추 자리
        g_cv.Icon(t.up ? 0xE898 : 0xE896, {in.l, y, in.l + 16, y + 18}, tc, 12);
        g_cv.Text(leaf, {in.l + 22, y, in.r - cb - rw - 14, y + 18}, col::Text(), {12.5f});
        g_cv.Text(right, {in.r - cb - 6 - rw, y + 1, in.r - cb - 6, y + 18}, col::Sub(), {11});
        Rect bar{in.l + 22, y + 22, in.r - cb - 6, y + 25};
        g_cv.Fill(bar, col::White(0.1f), 1.5f);
        if (f > 0) g_cv.Fill({bar.l, bar.t, bar.l + bar.w() * f, bar.b}, tc, 1.5f);
        std::wstring sz = SizeText(t.done) + L" / " + SizeText(t.total);
        float sw = g_cv.TextWidth(sz, {10.5f});
        g_cv.Text(dir, {in.l + 22, y + 27, in.r - cb - 6 - sw - 8, y + 41}, col::Sub(), {10.5f});
        g_cv.Text(sz, {in.r - cb - 6 - sw, y + 27, in.r - cb - 6, y + 41}, col::Muted(), {10.5f});
        g_cv.AddHit({in.l, y, in.r - cb - 4, y + 42}, H_XFER + k, dir + L"\\" + leaf + L"\n두 번 눌러 열기 · 오른쪽 클릭 메뉴");
        Btn(H_XCANCEL + k, {in.r - cb, y + 6, in.r, y + 32}, L"", 0xE711,
            t.up ? L"이 파일 올리기 취소\n지금 옮기던 것을 멈추고, 이 파일은 고치거나 [지금 동기화]를 누를 때까지 다시 올리지 않습니다.\nPC 파일은 그대로 남습니다."
                 : L"이 파일 받기 취소\n지금 받던 것을 멈추고, NAS 파일이 바뀌거나 [지금 동기화]를 누를 때까지 다시 받지 않습니다.\nNAS 파일은 그대로 남습니다.", 1);
        g_xferPaths.push_back(dir + L"\\" + leaf);
        g_xferRefs.push_back({ci, t.p});
        y += kNowRowH;
    }
    if ((int)xs.size() > shown)
        g_cv.Text(Fmt(L"외 %d개 더 처리 중", (int)xs.size() - shown), {in.l + 22, y, in.r, y + 16}, col::Muted(), {11});
}
static float NowHeight(const Overall& o) {
    float h = 12 + std::max(20.f + 18, 46.f) + 4 + 12;
    if (!o.xf.empty()) {
        int n = (int)o.xf.size();
        h += 8 + std::min(n, kNowRows) * kNowRowH + (n > kNowRows ? 18 : 0);
    }
    return h;
}

// 막힌 항목의 잡고 있는 앱을 다시 찾음 (3초마다)
static void RefreshStuckView(const Overall& o, bool force) {
    if (!force && GetTickCount64() - g_stuckViewAt < 3000 && g_stuckView.size() == o.stuck.size()) return;
    g_stuckViewAt = GetTickCount64();
    g_stuckView.clear();
    for (auto& [i, s] : o.stuck) {
        StuckView v{i, s, LocalPathOf(ConnName(i), W(s.p)), {}};
        if (s.locked) {
            DWORD me = GetCurrentProcessId();
            for (auto& h : FileHolders(v.abs)) if (h.pid != me) v.holders.push_back(h);
        }
        g_stuckView.push_back(std::move(v));
    }
}
static bool Killable(const std::wstring& name, DWORD pid) {
    if (pid <= 4) return false;
    std::wstring n = name; CharLowerBuffW(n.data(), (DWORD)n.size());
    for (const wchar_t* s : {L"explorer", L"windows 탐색기", L"시스템", L"system", L"defender", L"antimalware", L"synology"}) if (n.find(s) != std::wstring::npos) return false;
    return true;
}
static float StuckHeight() {
    float h = 12 + 22 + 6;
    for (auto& v : g_stuckView) h += 9 + 18 + 16 + 18 + (v.holders.empty() ? 0 : 6 + (float)v.holders.size() * 40) + 9 + 6;
    return h + 6;
}
static void DrawStuck(Rect r) {
    g_cv.Fill(r, Hex(0x22FF5A64), 12); g_cv.Stroke(r, Hex(0x70FF5A64), 12);
    Rect in = r.inset(14, 12);
    g_cv.Icon(0xE7BA, {in.l, in.t, in.l + 16, in.t + 20}, col::Red(), 14);
    g_cv.Text(L"동기화가 막혔습니다", {in.l + 24, in.t, in.r, in.t + 20}, Hex(0xFFFF9AA1), {13, DWRITE_FONT_WEIGHT_SEMI_BOLD});
    float y = in.t + 28;
    for (int k = 0; k < (int)g_stuckView.size(); k++) {
        auto& v = g_stuckView[k];
        float ih = 9 + 18 + 16 + 18 + (v.holders.empty() ? 0 : 6 + (float)v.holders.size() * 40) + 9;
        Rect it{in.l, y, in.r, y + ih};
        g_cv.Fill(it, Hex(0x30000000), 9);
        Rect ii = it.inset(11, 9);
        float bx = ii.r - 30;
        Btn(H_STUCKOPEN + k, {bx, ii.t, bx + 30, ii.t + 26}, L"", 0xE838, L"폴더 열기");
        float cw = BtnW(L"경로 복사", 0xE8C8, 12, 9); bx -= cw + 5;
        Btn(H_STUCKCOPY + k, {bx, ii.t, bx + cw, ii.t + 26}, L"경로 복사", 0xE8C8, L"막힌 경로를 클립보드에 복사");
        bx -= 35;
        Btn(H_STUCKFIND + k, {bx, ii.t, bx + 30, ii.t + 26}, L"", 0xE721, L"잡고 있는 앱 다시 찾기");
        float tx = ii.l, tr = bx - 8;
        uint64_t mins = (GetTickCount64() - v.s.since) / 60000;
        g_cv.Text(Leaf(W(v.s.p)), {tx, ii.t, tr, ii.t + 18}, col::Text(), {12.5f, DWRITE_FONT_WEIGHT_SEMI_BOLD});
        g_cv.Text(v.abs, {tx, ii.t + 18, tr, ii.t + 34}, col::Sub(), {11});
        g_cv.Text(W(v.s.why) + (v.s.fails ? Fmt(L" · %d번 실패", v.s.fails) : L"") + Fmt(L" · %llu분째", mins), {tx, ii.t + 36, ii.r, ii.t + 52}, Hex(0xFFFF9AA1), {11});
        float hy = ii.t + 58;
        for (int j = 0; j < (int)v.holders.size() && j < 10; j++) {
            auto& hd = v.holders[j];
            Rect hr{ii.l, hy, ii.r, hy + 34};
            g_cv.Fill(hr, col::White(0.12f), 7);
            g_cv.Icon(0xE7EF, {hr.l + 6, hr.t, hr.l + 26, hr.b}, col::Orange(), 13);
            g_cv.Text(hd.name, {hr.l + 32, hr.t + 2, hr.r - 100, hr.t + 18}, col::Text(), {12, DWRITE_FONT_WEIGHT_SEMI_BOLD});
            g_cv.Text(Fmt(L"이 파일을 열어 둠 · 프로세스 %u", hd.pid), {hr.l + 32, hr.t + 17, hr.r - 100, hr.b - 2}, Hex(0xFF9AA1AE), {10.5f});
            if (Killable(hd.name, hd.pid)) {
                float kw = BtnW(L"강제 종료", 0xE711, 11.5f, 10);
                Btn(H_KILL + k * 10 + j, {hr.r - kw - 6, hr.t + 4, hr.r - 6, hr.b - 4}, L"강제 종료", 0xE711,
                    L"이 프로그램을 강제로 끕니다. 저장하지 않은 내용은 사라집니다 (확인 창을 거침).", 3, 11.5f);
            }
            hy += 40;
        }
        y += ih + 6;
    }
}
static std::vector<std::wstring> g_heldDirAbs;   // [H_HELDDIR + k] 누르면 탐색기에서 보여 줄 폴더
static std::vector<std::tuple<int, std::string, bool>> g_heldKey;   // [H_HELDDEL/H_HELDRES + k] → (연결 번호, 묶음 폴더, PC에서 사라짐)
// 때 보이기: "11:40 (12분 전)" — 오늘이 아니면 "11/20 11:40 (3일 전)"
static std::wstring WhenAgo(int64_t ms) {
    if (ms <= 0) return L"";
    FILETIME ft; uint64_t t = (uint64_t)(ms + 11644473600000LL) * 10000ULL; ft.dwLowDateTime = (DWORD)t; ft.dwHighDateTime = (DWORD)(t >> 32);
    FILETIME lf; SYSTEMTIME st, now; FileTimeToLocalFileTime(&ft, &lf); FileTimeToSystemTime(&lf, &st); GetLocalTime(&now);
    FILETIME nf; GetSystemTimeAsFileTime(&nf);
    int64_t nowMs = (int64_t)((((uint64_t)nf.dwHighDateTime << 32) | nf.dwLowDateTime) / 10000ULL) - 11644473600000LL;
    int64_t s = (nowMs - ms) / 1000;
    std::wstring ago = s < 60 ? L"방금 전" : s < 3600 ? Fmt(L"%lld분 전", s / 60) : s < 86400 ? Fmt(L"%lld시간 전", s / 3600) : Fmt(L"%lld일 전", s / 86400);
    bool today = st.wYear == now.wYear && st.wMonth == now.wMonth && st.wDay == now.wDay;
    return (today ? Fmt(L"%02d:%02d", st.wHour, st.wMinute) : Fmt(L"%d/%d %02d:%02d", st.wMonth, st.wDay, st.wHour, st.wMinute)) + L" (" + ago + L")";
}
// 묶음별 판단: 휴지통에 있으면 직접 지운 것, 다른 동기화 작업에 같은 파일이 있으면 옮긴 것, 둘 다 아니면 알 수 없음
// 원인: 지움(휴지통·#recycle·다른 기기가 지움) / 옮김(다른 작업·동기화 밖) / 모름. 모두 원인이 밝혀지면 초록, 일부만이면 노랑, 하나도 모르면 주황
static std::wstring HeldVerdict(const Engine::HeldDir& d, Color* c) {
    *c = col::Sub();
    if (d.files <= 0) return d.lostOnPC ? L"빈 폴더만 사라짐" : L"NAS에서 빈 폴더만 사라짐";
    std::vector<std::wstring> parts;
    auto cnt = [&](int n) { return n >= d.files ? std::wstring(L"모두") : Fmt(L"%d개", n); };
    int known = 0;
    if (d.inBin > 0) { known += d.inBin; parts.push_back(L"지움 " + cnt(d.inBin) + L" — Windows 휴지통에 있음" + (d.binAtMs ? L" · " + WhenAgo(d.binAtMs) : L"")); }
    if (d.byPc > 0) {
        known += d.byPc;
        bool del = d.pcAct.rfind("지움", 0) == 0;
        parts.push_back(std::wstring(del ? L"지움 " : L"옮김 ") + cnt(d.byPc) + L" — '" + W(d.pcName) + L"'에서 " + W(d.pcAct) + (d.pcAtMs ? L" · " + WhenAgo(d.pcAtMs) : L""));
    }
    if (d.nasBin > 0) { known += d.nasBin; parts.push_back(L"지움 " + cnt(d.nasBin) + L" — NAS #recycle 에 있음 (DSM·파일 탐색기로 직접 지움)" + (d.nasBinAtMs ? L" · " + WhenAgo(d.nasBinAtMs) : L"")); }
    if (d.moved > 0) {   // 같은 이름·크기·시각 파일이 다른 동기화 폴더에 있음 → 옮긴 것으로 봄. 자리가 여럿이면 몇 곳인지
        known += d.moved;
        // 간 곳이 여럿이면 줄마다 하나씩 (많은 순 3곳까지, 나머지는 '외 N곳')
        std::vector<std::pair<int, std::string>> to; for (auto& [t, c] : d.movedTos) to.push_back({c, t});
        std::sort(to.begin(), to.end(), [](auto& a, auto& b) { return a.first > b.first; });
        // 확실한지: 파일 번호·서버 기록·inode 로 찾은 것 = 확인, 이름·크기·시각만 같은 것 = 짐작 (복사해 두고 지웠을 수도)
        int guess = d.moved - d.movedSure;
        std::wstring sure = guess == 0 ? L" (확인)" : d.movedSure == 0 ? L" (짐작 — 같은 이름·크기·시각 파일이 있음)" : Fmt(L" (확인 %d · 짐작 %d)", d.movedSure, guess);
        if (to.size() <= 1) parts.push_back(L"옮김 " + cnt(d.moved) + L" → '" + W(d.movedTo) + L"'" + sure);
        else {
            parts.push_back(L"옮김 " + cnt(d.moved) + Fmt(L" → %d곳", (int)to.size()) + sure);
            for (size_t i = 0; i < to.size() && i < 3; i++) parts.push_back(Fmt(L"      ↳ %d개 → '", to[i].first) + W(to[i].second) + L"'");
            if (to.size() > 3) { int r = 0; for (size_t i = 3; i < to.size(); i++) r += to[i].first; parts.push_back(Fmt(L"      ↳ %d개 → 그 밖 %d곳 (파일 목록에서 봄)", r, (int)to.size() - 3)); }
        }
    }
    if (d.movedOut > 0) { known += d.movedOut; parts.push_back(L"옮김 " + cnt(d.movedOut) + L" → 동기화 밖 " + W(d.movedOutTo)); }
    int unknown = std::max(0, d.files - known);
    if (unknown > 0)
        parts.push_back(L"원인 모름 " + cnt(unknown) + (d.lostOnPC ? L" — 휴지통·다른 자리에 없음 (Shift+Delete 또는 다른 드라이브로 옮김)"
                                                                   : L" — 기록·#recycle·다른 자리에 없음"));
    *c = unknown == 0 ? Hex(0xFF9FE3B0) : unknown < d.files ? Hex(0xFFFFD18A) : Hex(0xFFFFB86B);
    std::wstring s;
    for (auto& p : parts) s += (s.empty() ? L"" : L"\n") + p;
    return s;
}
static int HeldLines(const Engine::HeldDir& d) {
    if (d.files <= 0) return 1;
    int n = (d.inBin > 0) + (d.byPc > 0) + (d.nasBin > 0) + (d.moved > 0) + (d.movedOut > 0);
    if (d.moved > 0 && d.movedTos.size() > 1) n += (int)std::min<size_t>(d.movedTos.size(), 3) + (d.movedTos.size() > 3);
    int known = d.inBin + d.byPc + d.nasBin + d.moved + d.movedOut;
    return std::max(1, n + (known < d.files ? 1 : 0));
}
// ---------- 대량 삭제 보류: 원인별 카드 3장 (직접 지움 / 옮김 / 원인 모름) + [이대로 처리] ----------
//   묶음(폴더·방향)마다 원인으로 나눔: 원인 모름이 하나라도 있으면 '원인 모름' 카드 (그 안의 옮긴 것은 '옮김' 카드에서 함께 정함),
//   나머지는 옮긴 것이 있으면 '옮김', 아니면 '직접 지움'. 카드마다 [지우기|되살리기]를 골라 두고 맨 아래 한 번에 처리
enum { HK_DEL = 0, HK_MOVE = 1, HK_UNK = 2 };
struct HeldCard { int64_t n = 0; std::vector<int> dirs; std::vector<std::wstring> lines; std::vector<int> lineDir; };   // lineDir: 줄마다 묶음 번호
static uint64_t g_armDelAt = 0;   // [전부 지우기]를 한 번 누른 때 (4초 안에 한 번 더 누르면 진행)
static uint64_t g_batchReqAt = 0; static int g_batchReqN = 0; static bool g_batchReqDel = true;   // 누른 직후 엔진이 받기 전까지 보일 카드
static std::wstring g_heldHidden;   // 자리가 모자라 안 보인 묶음 (폴더 이름)
static size_t g_heldDrawn = 0;   // 창에 보인 묶음 수 ([이대로 처리]는 보인 것만)
static int HeldKind(const Engine::HeldDir& d) {
    int known = d.inBin + d.byPc + d.nasBin + d.moved + d.movedOut;
    if (d.files > 0 && known < d.files) return HK_UNK;
    bool mv = d.moved > 0 || d.movedOut > 0 || (d.byPc > 0 && d.pcAct.rfind("지움", 0) != 0);
    return mv ? HK_MOVE : HK_DEL;
}
static std::wstring HeldShort(const Engine::HeldDir& d, int ci) {   // 폴더 끝 두 단계: "2025 › 여행"
    std::wstring rel = W(d.rel);
    if (rel.empty()) return ConnName(ci);
    size_t a = rel.find_last_of(L"/\\");
    if (a == std::wstring::npos) return rel;
    size_t b = a ? rel.find_last_of(L"/\\", a - 1) : std::wstring::npos;
    return (b == std::wstring::npos ? rel.substr(0, a) : rel.substr(b + 1, a - b - 1)) + L" › " + rel.substr(a + 1);
}
static void HeldCards(const Overall& o, HeldCard c[3]) {
    for (size_t k = 0; k < o.heldDirs.size(); k++) {
        auto& [ci, d] = o.heldDirs[k];
        int kind = HeldKind(d);
        std::wstring name = HeldShort(d, ci), side = d.lostOnPC ? L"PC에서 사라짐" : L"NAS에서 사라짐";
        if (kind == HK_UNK) {
            int un = std::max(0, d.files - (d.inBin + d.byPc + d.nasBin + d.moved + d.movedOut));
            c[HK_UNK].n += d.n - d.moved; c[HK_UNK].dirs.push_back((int)k);
            c[HK_UNK].lines.push_back(name + Fmt(L" · %d개 · ", d.files > 0 ? un : d.n) + side); c[HK_UNK].lineDir.push_back((int)k);
            if (d.moved > 0) { c[HK_MOVE].n += d.moved; c[HK_MOVE].lines.push_back(name + Fmt(L" · %d개 → '", d.moved) + W(d.movedTo) + L"'"); c[HK_MOVE].lineDir.push_back((int)k); }
        } else if (kind == HK_MOVE) {
            c[HK_MOVE].n += d.n; c[HK_MOVE].dirs.push_back((int)k);
            std::wstring to = d.moved > 0 ? L"→ '" + W(d.movedTo) + L"'" : d.movedOut > 0 ? L"→ 동기화 밖 " + W(d.movedOutTo) : L"'" + W(d.pcName) + L"'에서 옮김";
            c[HK_MOVE].lines.push_back(name + Fmt(L" · %d개 ", d.n) + to); c[HK_MOVE].lineDir.push_back((int)k);
        } else {
            c[HK_DEL].n += d.n; c[HK_DEL].dirs.push_back((int)k);
            std::wstring why = d.inBin > 0 ? L"PC 휴지통에 있음" : d.nasBin > 0 ? L"NAS #recycle 에 있음" : d.byPc > 0 ? L"'" + W(d.pcName) + L"'에서 지움" : L"빈 폴더";
            c[HK_DEL].lines.push_back(name + Fmt(L" · %d개 · ", d.n) + why); c[HK_DEL].lineDir.push_back((int)k);
        }
    }
}
// ---------- 묶음 줄: ▸ 폴더 · 개수 · 크기 · 사라진 쪽 + [모두 ✕ / 모두 ↺ / 30↺ 2✕]. ▸ 를 누르면 파일마다 고름 ----------
static const float kRowH = 34.f;       // 묶음 줄 (두 줄: 이름·개수 / 근거·예시)
static const float kFileH = 18.f;      // 펼친 파일 줄
static int kFilesPage = 8;             // 한 번에 보이는 파일 수 (◂ ▸ 로 넘김) — 창에 남은 자리만큼 3~8개
static std::wstring HeldLineKey(const Overall& o, int k) { auto& [ci, d] = o.heldDirs[k]; return std::to_wstring(ci) + L"|" + W(d.rel) + (d.lostOnPC ? L"|pc" : L"|nas"); }
static bool HeldOwns(const HeldCard& c, int k) { return std::find(c.dirs.begin(), c.dirs.end(), k) != c.dirs.end(); }
// 이 카드의 이 묶음을 지우나 (줄에서 따로 고른 것이 없으면 카드의 선택). 원인 모름 묶음 안의 옮긴 것(그 카드가 소유하지 않는 줄)은 카드를 따름
static bool HeldLineDel(const Overall& o, int card, int k) {
    auto it = g_lineDel.find(HeldLineKey(o, k) + L"#" + std::to_wstring(card));
    return it != g_lineDel.end() ? it->second : g_hcDel[card];
}
// 파일마다 따로 고른 것: [줄 키#카드] → (경로 → 지움?)
static int g_heldPage = 0;
static std::vector<Engine::HeldItem> g_heldFiles;   // 펼친 줄의 파일 (그 카드에 속한 것만)
static int g_heldFilesN = 0;
static int64_t HeldLineN(const Overall& o, int card, int k) {   // 이 카드의 이 줄 개수
    auto& d = o.heldDirs[k].second;
    int kind = HeldKind(d);
    if (kind == HK_UNK) return card == HK_MOVE ? d.moved : d.n - d.moved;
    return d.n;
}
// 이 줄에서 지움·되살림 개수 (파일마다 고른 것 반영)
static void HeldLineCount(const Overall& o, int card, int k, int64_t& nd, int64_t& nr) {
    bool base = HeldLineDel(o, card, k);
    int64_t n = HeldLineN(o, card, k), flip = 0;
    auto f = g_fileDel.find(HeldLineKey(o, k) + L"#" + std::to_wstring(card));
    if (f != g_fileDel.end()) for (auto& [p, del] : f->second) if (del != base) flip++;
    flip = std::min(flip, n);
    nd = base ? n - flip : flip; nr = n - nd;
}
static void HeldTotals(const Overall& o, const HeldCard c[3], int64_t& nd, int64_t& nr) {
    nd = nr = 0;
    for (int i = 0; i < 3; i++)
        for (int k : c[i].lineDir) { int64_t a, b; HeldLineCount(o, i, k, a, b); nd += a; nr += b; }
}
static void HeldLoadFiles(const Overall& o, int card, int k) {
    g_heldFiles.clear();
    auto& [ci, d] = o.heldDirs[k];
    std::vector<Engine::HeldItem> v;
    if (g_heldDemo) {   // 화면 시험: 가짜 파일
        for (int j = 0; j < (card < 0 ? d.n : HeldLineN(o, card, k)) && j < 400; j++) {
            Engine::HeldItem h; h.p = d.rel + "/" + (card == HK_MOVE ? "IMG_" : "파일_") + std::to_string(1000 + j) + (j % 3 ? ".jpg" : ".pdf");
            h.size = 1000000 + j * 37000; h.mtime = 1765000000000LL - j * 86400000LL; h.why = card == HK_MOVE ? 'm' : card == HK_DEL ? 'b' : 'u'; h.lostOnPC = d.lostOnPC; v.push_back(h);
        }
    } else if (ci < (int)g_engines.size()) v = g_engines[ci]->HeldItems(d.rel, d.lostOnPC);
    for (auto& h : v) if (card < 0 || (h.why == 'm') == (card == HK_MOVE) || HeldKind(d) != HK_UNK) g_heldFiles.push_back(std::move(h));
    std::sort(g_heldFiles.begin(), g_heldFiles.end(), [](auto& a, auto& b) { return a.p < b.p; });
    g_heldFilesN = (int)g_heldFiles.size();
}
// 한 묶음을 펼친 동안 다른 카드는 제목 줄만 (펼친 파일 목록에 자리를 줌)
static bool HeldCardFolded(const HeldCard& c, int card, const Overall& o) {
    if (g_heldOpen.empty()) return false;
    for (int k : c.lineDir) if (g_heldOpen == HeldLineKey(o, k) + L"#" + std::to_wstring(card)) return false;
    return true;
}
static float HeldCardH(const HeldCard& c, int card, const Overall& o) {
    if (HeldCardFolded(c, card, o)) return 31.f;
    float h = 31.f + kRowH * (float)c.lineDir.size();
    for (int k : c.lineDir) if (g_heldOpen == HeldLineKey(o, k) + L"#" + std::to_wstring(card))
        h += std::min<int>(kFilesPage, std::max(1, g_heldFilesN - g_heldPage * kFilesPage)) * kFileH + 26.f;
    return h;
}
static int64_t g_heldShownN = 0;   // 카드에 보인 개수 (나머지는 처리 뒤 다시 보임)
static std::map<std::wstring, uint64_t> g_heldBusy;   // 누른 줄 (엔진이 처리할 때까지 '처리 중', 30초)
static bool HeldBusy(const std::wstring& k) { auto f = g_heldBusy.find(k); return f != g_heldBusy.end() && GetTickCount64() - f->second < 30000; }
// 오른쪽 끝에 [지움][되살림] 작은 단추 두 개 — 누르면 바로 처리. 돌려주는 값: 단추들의 왼쪽 끝
static float HeldBtns(float right, float top, float h, int idDel, int idRes, const wchar_t* delL, const wchar_t* resL, bool resFirst, float fs, const std::wstring& tipDel, const std::wstring& tipRes) {
    float wd = BtnW(delL, 0, fs, 7), wr = BtnW(resL, 0, fs, 7);
    Rect rr{right - (resFirst ? wd : 0) - wr - (resFirst ? 3 : 0), top, 0, top + h}; rr.r = rr.l + wr;
    Rect rd{0, top, 0, top + h};
    if (resFirst) { rd.l = rr.r + 3; rd.r = rd.l + wd; } else { rd.r = right - wr - 3; rd.l = rd.r - wd; rr.l = right - wr; rr.r = right; }
    bool hd = g_cv.hover == idDel, hr = g_cv.hover == idRes;
    g_cv.Fill(rd, hd ? Hex(0xFF3B6FD8) : Hex(0x403B6FD8), 5);
    g_cv.Fill(rr, hr ? Hex(0xFF2E8B57) : Hex(0x402E8B57), 5);
    g_cv.Text(delL, rd, hd ? col::White(1) : Hex(0xFFB8CCFF), {fs, DWRITE_FONT_WEIGHT_NORMAL, ui::Center});
    g_cv.Text(resL, rr, hr ? col::White(1) : Hex(0xFFA8E6C4), {fs, DWRITE_FONT_WEIGHT_NORMAL, ui::Center});
    g_cv.AddHit(rd, idDel, tipDel); g_cv.AddHit(rr, idRes, tipRes);
    return std::min(rd.l, rr.l);
}
static std::vector<std::pair<int, int>> g_hlineAt;   // [H_HLINE/H_HEXP + j] → (카드, 묶음 번호)
// ---------- 대량 삭제 보류 (0.5.55 모양으로 되돌림, 맨 아래 단추 줄 없음) ----------
//   묶음마다: 경로(한 줄 전체) / 원인 줄들 / ▸ 개수·쪽·크기·예시 + [되살리기][지우기] (누르면 바로)
//   ▸ 를 누르면 그 묶음 파일을 펼쳐 파일마다 [되살리기][지우기]
static float HeldOpenH(const Overall& o, int k) {
    if (g_heldOpen != HeldLineKey(o, k) + L"#-1") return 0;
    return std::min<int>(kFilesPage, std::max(1, g_heldFilesN - g_heldPage * kFilesPage)) * kFileH + 26.f;
}
// 묶음 안을 실제로 지워진 하위 폴더별로 나눔 (개수 많은 순 5개 + 그 밖). 3초마다 다시 셈
struct HeldSub { std::string rel; int n = 0; int64_t bytes = 0; std::vector<std::pair<std::string, bool>> items; };
struct HeldSubs { uint64_t at = 0; std::vector<HeldSub> v; int restDirs = 0, restN = 0; };
static std::map<std::wstring, HeldSubs> g_heldSubs;
static const HeldSubs& HeldSubsOf(const Overall& o, int k) {
    auto& c = g_heldSubs[HeldLineKey(o, k)];
    uint64_t now = GetTickCount64();
    if (c.at && now - c.at < 3000) return c;
    c = HeldSubs{}; c.at = now;
    auto& [ci, d] = o.heldDirs[k];
    std::vector<Engine::HeldItem> v;
    if (g_heldDemo) {
        const char* sd[] = {"TEMP/개인개발/옛 작업", "TEMP/사진/2024", "문서/보고서"};
        for (int j = 0; j < d.n && j < 400; j++) { Engine::HeldItem h; h.p = d.rel + "/" + sd[j % 3] + "/파일_" + std::to_string(j) + ".jpg"; h.size = 1000000; h.lostOnPC = d.lostOnPC; v.push_back(h); }
    } else if (ci < (int)g_engines.size()) v = g_engines[ci]->HeldItems(d.rel, d.lostOnPC);
    auto parentOf = [&](const std::string& p, int depth) {
        std::string r = p.size() > d.rel.size() + 1 && p.compare(0, d.rel.size(), d.rel) == 0 ? p.substr(d.rel.empty() ? 0 : d.rel.size() + 1) : p;
        size_t q = r.find_last_of('/'); r = q == std::string::npos ? "" : r.substr(0, q);
        if (depth > 0) { size_t at = 0; for (int i = 0; i < depth && at != std::string::npos; i++) { at = r.find('/', at ? at + 1 : 0); } if (at != std::string::npos) r = r.substr(0, at); }
        return r;
    };
    // 깊이: 전체 → 폴더가 5개를 넘으면 세 단계, 두 단계, 한 단계까지 줄여 봄
    std::map<std::string, HeldSub> m;
    for (int depth : {0, 3, 2, 1}) {
        m.clear();
        for (auto& h : v) { auto& s = m[parentOf(h.p, depth)]; s.n++; s.bytes += h.size; s.items.push_back({h.p, h.lostOnPC}); }
        if (m.size() <= 5) break;
    }
    for (auto& [r, s] : m) { s.rel = r; c.v.push_back(std::move(s)); }
    std::sort(c.v.begin(), c.v.end(), [](auto& a, auto& b) { return a.n > b.n; });
    if (c.v.size() > 5) { for (size_t i = 5; i < c.v.size(); i++) { c.restDirs++; c.restN += c.v[i].n; } c.v.resize(5); }
    if (c.v.size() == 1 && c.v[0].rel.empty() && !c.restDirs) c.v.clear();   // 묶음 폴더 바로 안뿐이면 나눌 것 없음
    return c;
}
static const float kSubH = 21.f;
static float HeldSubsH(const Overall& o, int k) { auto& c = HeldSubsOf(o, k); return c.v.empty() ? 0.f : kSubH * (float)c.v.size() + (c.restDirs ? 16.f : 0.f) + 4.f; }
static float HeldRowH(const Overall& o, int k) { return 22.f + 16.f * (float)HeldLines(o.heldDirs[k].second) + HeldSubsH(o, k) + 28.f + HeldOpenH(o, k); }
static float HeldHeight(const Overall& o) {
    float h = 24 + 114;
    for (int k = 0; k < (int)o.heldDirs.size(); k++) h += HeldRowH(o, k);
    int64_t shown = 0; for (auto& [ci, d] : o.heldDirs) shown += d.n;
    if (o.held > shown) h += 18;
    return h;
}
static void DrawHeld(Rect r, const Overall& o) {
    g_cv.Fill(r, Hex(0x22F5B544), 12); g_cv.Stroke(r, Hex(0x70F5B544), 12);
    Rect in = r.inset(14, 12);
    g_heldDirAbs.clear(); g_heldKey.clear(); g_hlineAt.clear();
    g_heldDrawn = o.heldDirs.size();
    // 제목 오른쪽: 카드 전체를 한 번에 — 꽉 찬 색의 큰 단추 (아래 폴더 단추와 구분)
    {
        int64_t n = o.held, by = o.heldBytes;   // 안 보이는 묶음까지 전부
        // 테두리 단추: 색은 테두리·글자에만 (카드 노란 바탕과 부딪히지 않게), 카드 폭을 반씩
        auto ob = [&](int id, Rect rc, UINT32 icon, const wchar_t* t, UINT32 c, const std::wstring& tip) {
            bool hv = g_cv.hover == id;
            if (hv) g_cv.Fill(rc, Hex((c & 0x00FFFFFF) | 0x26000000), 8);
            g_cv.Stroke(rc, Hex(c), 8, 1.5f);
            float tw = g_cv.TextWidth(t, {12.5f, DWRITE_FONT_WEIGHT_SEMI_BOLD}) + 22, x = (rc.l + rc.r - tw) / 2;
            g_cv.Icon(icon, {x, rc.t, x + 16, rc.b}, Hex(c), 13);
            g_cv.Text(t, {x + 22, rc.t, rc.r, rc.b}, Hex(c), {12.5f, DWRITE_FONT_WEIGHT_SEMI_BOLD});
            g_cv.AddHit(rc, id, tip);
        };
        bool pc = !o.heldDirs.empty() && o.heldDirs[0].second.lostOnPC;
        float bt = in.t + 44, half = (in.r - in.l - 8) / 2;
        Rect rRes{in.l, bt, in.l + half, bt + 32}, rDel{in.r - half, bt, in.r, bt + 32};
        ob(H_HALLRES, rRes, 0xE777, Fmt(L"전부 되살리기 (%lld)", n).c_str(), 0xFF7FE0B0, pc ? L"안 보이는 묶음까지 모두 지금 PC에 다시 만듭니다 (NAS에서 받아 옴)" : L"안 보이는 묶음까지 모두 지금 NAS에 다시 올립니다 (PC 파일로)");
        bool armed = g_armDelAt && GetTickCount64() - g_armDelAt < 4000;
        ob(H_HALLDEL, rDel, armed ? 0xE73E : 0xE74D, armed ? L"한 번 더 누르면 지움" : Fmt(L"전부 지우기 (%lld)", n).c_str(), armed ? 0xFFFFC46B : 0xFFFF9A90, pc ? L"안 보이는 묶음까지 모두 지금 NAS에서도 지웁니다 (#recycle 로 가서 되살릴 수 있음)" : L"안 보이는 묶음까지 모두 지금 PC에서도 지웁니다 (휴지통으로 가서 되살릴 수 있음)");
        g_cv.Text(Fmt(L"%d묶음 · %lld개", std::max(o.heldGroups, (int)o.heldDirs.size()), n) + (by > 0 ? L" · " + SizeText(by) : L"") + (o.heldSince ? L" · 처음 알아챈 때 " + WhenAgo(o.heldSince) : L""),
                  {in.l + 24, in.t + 22, in.r, in.t + 40}, col::Sub(), {11, DWRITE_FONT_WEIGHT_NORMAL, ui::Left, false, true});
    }
    g_cv.Icon(0xE769, {in.l, in.t, in.l + 16, in.t + 20}, col::Orange(), 14);
    g_cv.Text(Fmt(L"한 번에 %lld개가 지워져서 삭제를 멈췄습니다", o.held), {in.l + 24, in.t, in.r, in.t + 20}, Hex(0xFFFFD18A), {13, DWRITE_FONT_WEIGHT_SEMI_BOLD, ui::Left, false, true});
    g_cv.Text(L"폴더마다 고르려면 아래 [되살리기]·[지우기] (누르면 바로 진행). ▸ 파일 이름 보기. 다른 동기화는 계속합니다.",
              {in.l + 2, in.t + 82, in.r, in.t + 112}, Hex(0xFF8A9099), {10.5f, DWRITE_FONT_WEIGHT_NORMAL, ui::Left, true, true});
    float ry = in.t + 114;
    for (int k = 0; k < (int)o.heldDirs.size(); k++) {
        auto& [ci, d] = o.heldDirs[k];
        std::wstring abs = LocalPathOf(ConnName(ci), W(d.rel));
        g_heldDirAbs.push_back(abs); g_heldKey.push_back({ci, d.rel, d.lostOnPC});
        int j = (int)g_hlineAt.size(); g_hlineAt.push_back({-1, k});
        std::wstring lk = HeldLineKey(o, k) + L"#-1";
        bool open = g_heldOpen == lk;
        // 1줄: 경로 — 줄 전체를 씀. 그래도 길면 앞쪽만 줄임 (C:\…\4.WORKING\.20250524)
        Rect row{in.l + 6, ry, in.r, ry + 22};
        int idD = H_HELDDIR + k;
        if (g_cv.hover == idD) g_cv.Fill(row, Hex(0x18FFFFFF), 6);
        g_cv.Icon(0xE8B7, {row.l + 2, row.t + 2, row.l + 18, row.b - 2}, col::Orange(), 12);
        std::wstring shown = abs; float maxw = row.w() - 30;
        for (size_t cut = 3; g_cv.TextWidth(shown, {11.5f}) > maxw;) {
            size_t q = abs.find(L'\\', cut);
            if (q == std::wstring::npos) break;
            shown = abs.substr(0, 3) + L"…" + abs.substr(q); cut = q + 1;
        }
        g_cv.Text(shown, {row.l + 24, row.t, row.r - 4, row.b}, col::Text(), {11.5f});
        Color vc; std::wstring verdict = HeldVerdict(d, &vc);
        g_cv.AddHit(row, idD, abs + L"\n" + verdict + L"\n누르면 탐색기에서 이 자리를 보여 줍니다", false);
        // 원인 줄들
        float ly = ry + 21;
        for (size_t a = 0, b; a <= verdict.size(); a = b + 1) {
            b = verdict.find(L'\n', a); if (b == std::wstring::npos) b = verdict.size();
            g_cv.Text(verdict.substr(a, b - a), {row.l + 24, ly, in.r - 6, ly + 16}, vc, {11, DWRITE_FONT_WEIGHT_NORMAL, ui::Left, false, true});
            ly += 16;
        }
        // 지워진 자리: 하위 폴더마다 개수·크기 + [되살리기][지우기]
        {
            auto& sc = HeldSubsOf(o, k);
            float sy = ly + 2;
            for (int s = 0; s < (int)sc.v.size(); s++) {
                auto& sb = sc.v[s];
                Rect sr{row.l + 20, sy, in.r, sy + kSubH - 2};
                std::wstring sk = HeldLineKey(o, k) + L"/" + W(sb.rel);
                float bl3 = sr.r;
                if (HeldBusy(sk)) { g_cv.Text(L"처리 중…", {sr.r - 80, sr.t, sr.r, sr.b}, col::Muted(), {10.5f, DWRITE_FONT_WEIGHT_NORMAL, ui::Right}); bl3 = sr.r - 84; }
                else if (k < 5 && s < 6) bl3 = HeldBtns(sr.r, sr.t + 1, sr.h() - 2, H_HSUB + k * 12 + s * 2, H_HSUB + k * 12 + s * 2 + 1, L"지우기", L"되살리기", true, 10,
                    Fmt(L"%d개를 지금 ", sb.n) + (d.lostOnPC ? L"NAS에서도 지웁니다 (#recycle 로 감)" : L"PC에서도 지웁니다 (휴지통으로 감)"),
                    Fmt(L"%d개를 지금 ", sb.n) + (d.lostOnPC ? L"PC에 되살립니다 (NAS에서 받아 옴)" : L"NAS에 되살립니다 (PC 파일로)"));
                std::wstring sp = sb.rel.empty() ? L"(이 폴더 바로 안)" : W(sb.rel); for (auto& ch : sp) if (ch == L'/') ch = L'\\';
                g_cv.Icon(0xE8B7, {sr.l, sr.t + 2, sr.l + 14, sr.b - 2}, Hex(0xFFC9A25A), 10);
                std::wstring info = Fmt(L"%d개", sb.n) + (sb.bytes > 0 ? L" · " + SizeText(sb.bytes) : L"");
                float iw = g_cv.TextWidth(info, {10.5f}) + 8;
                g_cv.Text(sp, {sr.l + 18, sr.t, bl3 - iw - 6, sr.b}, col::Text(), {11, DWRITE_FONT_WEIGHT_NORMAL, ui::Left, false, true});
                g_cv.Text(info, {bl3 - iw - 4, sr.t, bl3 - 6, sr.b}, Hex(0xFF9AA3AD), {10.5f, DWRITE_FONT_WEIGHT_NORMAL, ui::Right});
                g_cv.AddHit({sr.l, sr.t, bl3 - 4, sr.b}, 0, abs + L"\\" + sp, false);
                sy += kSubH;
            }
            if (sc.restDirs) { g_cv.Text(Fmt(L"그 밖 폴더 %d곳 · %d개 — 아래 [모두 …] 단추로 함께 처리", sc.restDirs, sc.restN), {row.l + 38, sy, in.r, sy + 16}, col::Muted(), {10.5f}); sy += 16; }
            if (!sc.v.empty()) ly = sy + 4 - 2;
        }
        // ▸ 개수 · 쪽 · 크기 · 예시 + [모두 되살리기][모두 지우기]
        float by = ly + 2;
        float bl = in.r;
        if (o.heldDirs.size() <= 1) {}   // 묶음이 하나면 맨 아래 [전부 …] 로 충분
        else if (HeldBusy(lk)) { g_cv.Text(L"처리 중…", {in.r - 80, by, in.r, by + 22}, col::Muted(), {11, DWRITE_FONT_WEIGHT_NORMAL, ui::Right}); bl = in.r - 84; }
        else {
            bool multi = !HeldSubsOf(o, k).v.empty();
            const wchar_t* lr = multi ? L"모두 되살리기" : L"되살리기"; const wchar_t* ld = multi ? L"모두 지우기" : L"지우기";
            float bw1 = BtnW(lr, 0xE777, 11, 8), bw2 = BtnW(ld, 0xE74D, 11, 8);
            Rect rRes{in.r - bw1 - bw2 - 6, by, in.r - bw2 - 6, by + 22}, rDel{in.r - bw2, by, in.r, by + 22};
            Btn(H_HELDRES + k, rRes, lr, 0xE777,
                d.lostOnPC ? L"이 묶음을 지금 PC에 다시 만듭니다 (NAS에서 받아 옴). 다른 묶음은 그대로 기다립니다."
                           : L"이 묶음을 지금 NAS에 다시 올립니다 (PC 파일로). 다른 묶음은 그대로 기다립니다.", 0, 11);
            Btn(H_HELDDEL + k, rDel, ld, 0xE74D,
                d.lostOnPC ? L"이 묶음을 지금 NAS에서도 지웁니다 (#recycle 로 가서 되살릴 수 있음)."
                           : L"이 묶음을 지금 PC에서도 지웁니다 (휴지통으로 가서 되살릴 수 있음).", 0, 11);
            bl = rRes.l;
        }
        std::wstring ex = Fmt(L"%d개 · ", d.n) + (d.lostOnPC ? L"PC에서 사라짐" : L"NAS에서 사라짐");
        if (d.files > 0 && d.bytes > 0) ex += L" · " + SizeText(d.bytes);
        for (size_t q = 0; q < d.samples.size(); q++) ex += (q == 0 ? L" · 예: " : L", ") + W(d.samples[q]);
        if (d.files > (int)d.samples.size() && !d.samples.empty()) ex += L" …";
        Rect er{row.l + 6, by, bl - 6, by + 22};
        int idE = H_HEXP + j;
        if (g_cv.hover == idE) g_cv.Fill(er, col::White(0.07f), 5);
        g_cv.Text(std::wstring(open ? L"▾ " : L"▸ ") + ex, {er.l + 4, er.t + 3, er.r, er.b - 3}, g_cv.hover == idE ? col::Sub() : col::Muted(), {10.5f, DWRITE_FONT_WEIGHT_NORMAL, ui::Left, false, true});
        g_cv.AddHit(er, idE, open ? L"파일 목록 접기" : L"누르면 이 묶음의 파일 이름을 펼쳐 봅니다");
        float fy0 = by + 26;
        if (open) {
            if (g_heldFilesN > 0 && g_heldPage * kFilesPage >= g_heldFilesN) g_heldPage = (g_heldFilesN - 1) / kFilesPage;
            int first = g_heldPage * kFilesPage, last = std::min(g_heldFilesN, first + kFilesPage);
            Rect box{row.l + 20, fy0, in.r, fy0 + HeldOpenH(o, k) - 4};
            g_cv.Fill(box, Hex(0x40000000), 6);
            float fy = box.t + 3;
            if (g_heldFilesN == 0) { g_cv.Text(L"파일 목록을 아직 모으는 중입니다 — 잠시 뒤 다시 펼쳐 주세요", {box.l + 8, fy, box.r, fy + kFileH}, col::Muted(), {10.5f}); fy += kFileH; }
            for (int f = first; f < last; f++) {
                auto& h = g_heldFiles[f];
                Rect fr{box.l + 6, fy, box.r - 6, fy + kFileH};
                std::wstring leaf = W(h.p.size() > d.rel.size() + 1 && h.p.compare(0, d.rel.size(), d.rel) == 0 && !d.rel.empty() ? h.p.substr(d.rel.size() + 1) : h.p);
                for (auto& ch : leaf) if (ch == L'/') ch = L'\\';
                const wchar_t* wy = h.why == 'b' ? L"휴지통" : h.why == 'm' ? L"옮김" : h.why == 'o' ? L"밖으로 옮김" : h.why == 'p' ? L"다른 PC" : h.why == 'r' ? L"#recycle" : L"모름";
                float bl2 = fr.r;
                std::wstring wys = wy;   // 같은 파일이 있는 자리는 폴더 이름까지 (전체 경로는 마우스를 올리면)
                if (h.why == 'm' && !h.to.empty()) { std::wstring t = W(h.to); size_t sl = t.find_last_of(L'/'); wys = L"→ " + (sl == std::wstring::npos ? t : t.substr(sl + 1)) + (h.sure ? L"" : L" (짐작)"); }
                float rw = std::min(fr.w() * 0.45f, g_cv.TextWidth(SizeText(h.size) + L" · " + wys, {10.5f}) + 8);
                g_cv.Text(SizeText(h.size) + L" · " + wys, {bl2 - rw, fr.t, bl2 - 6, fr.b}, Hex(0xFF7D838C), {10.5f, DWRITE_FONT_WEIGHT_NORMAL, ui::Right, false, true});
                g_cv.Text(leaf, {fr.l + 2, fr.t, bl2 - rw - 2, fr.b}, col::Text(), {11, DWRITE_FONT_WEIGHT_NORMAL, ui::Left, false, true});
                g_cv.AddHit({fr.l, fr.t, bl2 - 4, fr.b}, 0, W(h.p) + (h.to.empty() ? L"" : (h.sure ? L"\n옮겨 간 곳 (확인): " : L"\n같은 이름·크기·시각 파일 (짐작 — 복사본일 수도): ") + W(h.to)), false);
                fy += kFileH;
            }
            Rect pr{box.l + 6, fy + 1, box.r - 6, fy + 19};
            g_cv.Text(Fmt(L"%d–%d / %d", g_heldFilesN ? first + 1 : 0, last, g_heldFilesN), pr, col::Muted(), {10.5f, DWRITE_FONT_WEIGHT_NORMAL, ui::Center});
            if (g_heldPage > 0) { Rect pb{pr.l, pr.t, pr.l + 70, pr.b}; g_cv.Text(L"◂ 이전", pb, g_cv.hover == H_HPAGE ? col::Text() : Hex(0xFF8AB4FF), {10.5f}); g_cv.AddHit(pb, H_HPAGE, L"이전"); }
            if (last < g_heldFilesN) { Rect nb{pr.r - 70, pr.t, pr.r, pr.b}; g_cv.Text(L"다음 ▸", nb, g_cv.hover == H_HPAGE + 1 ? col::Text() : Hex(0xFF8AB4FF), {10.5f, DWRITE_FONT_WEIGHT_NORMAL, ui::Right}); g_cv.AddHit(nb, H_HPAGE + 1, L"다음"); }
        }
        ry += HeldRowH(o, k);
    }
    int64_t shown = 0; for (auto& [ci, d] : o.heldDirs) shown += d.n;
    g_heldShownN = shown;
    if (o.held > shown) { g_cv.Text(Fmt(L"자리가 모자라 안 보임 %lld개", o.held - shown) + (g_heldHidden.empty() ? L"" : L": " + g_heldHidden) + L" — [전부] 단추에는 들어감", {in.l + 24, ry, in.r, ry + 16}, col::Muted(), {10.5f}); ry += 18; }
    // ('그중 N개는 … 옮겨진 것으로 보입니다' 줄은 묶음마다 '옮김 N개 → …' 와 겹쳐서 뺌)
}

// ---------- 누르면 바로 처리: 카드 전부 / 묶음 하나 / 파일 하나 ----------
// 원인 모름을 지울 때만 한 번 묻습니다 (휴지통이나 다른 자리에서 찾지 못한 것)
static bool HeldAskUnknown(int64_t n) {
    if (n <= 0) return true;
    std::wstring m = Fmt(L"원인을 모르는 %lld개를 지웁니다.\n휴지통이나 다른 자리에서 찾지 못한 파일들입니다.\n(PC는 휴지통, NAS는 #recycle 로 가서 나중에 되살릴 수 있습니다)\n\n지울까요?", n);
    return MessageBoxW(g_pop, m.c_str(), L"Mydrive · 확인", MB_OKCANCEL | MB_ICONWARNING | MB_DEFBUTTON2) == IDOK;
}
// 묶음 하나(카드 card 의 줄 k)를 지우거나 되살림. 원인 모름 묶음 안의 옮긴 것(옮김 카드의 줄)은 그 파일만
static int64_t HeldDoLine(const Overall& o, const HeldCard c[3], int card, int k, bool del) {
    auto& [ci, d] = o.heldDirs[k];
    if (ci >= (int)g_engines.size()) return 0;
    g_heldBusy[HeldLineKey(o, k) + L"#" + std::to_wstring(card)] = GetTickCount64();
    if (g_heldDemo) return HeldLineN(o, card, k);
    if (HeldOwns(c[card], k)) {
        if (del) g_engines[ci]->ConfirmDir(d.rel, d.lostOnPC); else g_engines[ci]->RestoreDir(d.rel, d.lostOnPC);
        return HeldLineN(o, card, k);
    }
    std::vector<std::pair<std::string, bool>> v;
    for (auto& h : g_engines[ci]->HeldItems(d.rel, d.lostOnPC)) if (h.why == 'm') v.push_back({h.p, h.lostOnPC});
    if (del) g_engines[ci]->ConfirmPaths(v); else g_engines[ci]->RestorePaths(v);
    return (int64_t)v.size();
}

// 최근 작업 목록 (오른쪽에 시각, 마우스를 올리면 복사 버튼)
static void DrawRecent(Rect r) {
    g_rcRecent = r;
    g_cv.PushClip(r);
    g_recentPaths.clear();
    const float rh = 44;
    std::vector<const EvRow*> rows;
    for (auto& e : g_events) if (e.cat != C_INFO) rows.push_back(&e);
    float maxScroll = std::max(0.f, rows.size() * rh - r.h());
    g_scrollRecent = std::clamp(g_scrollRecent, 0.f, maxScroll);
    int first = (int)(g_scrollRecent / rh);
    for (int i = first; i < (int)rows.size(); i++) {
        float y = r.t + i * rh - g_scrollRecent;
        if (y > r.b) break;
        const EvRow& e = *rows[i];
        int idx = (int)g_recentPaths.size();
        g_recentPaths.push_back(LocalPathOf(e.conn, e.path));
        Rect row{r.l, y, r.r, y + rh - 2};
        bool hot = g_cv.hover == H_RECENT + idx || g_cv.hover == H_RECENTCOPY + idx;
        if (hot) g_cv.Fill(row, col::White(0.07f), 8);
        g_cv.AddHit(row, H_RECENT + idx, CatName(e.cat) + std::wstring(L"\n") + g_recentPaths.back() + (e.extra.empty() ? L"" : L"\n" + e.extra), false);
        g_cv.Icon(CatGlyph(e.cat), {row.l + 6, row.t, row.l + 30, row.b}, CatColor(e.cat), 14);
        std::wstring folder = ParentOf(g_recentPaths.back());   // 실제 폴더 경로 (C:\...)
        if (e.cat == C_MOVE || e.cat == C_ERR || e.cat == C_WAIT || e.cat == C_CONFLICT || e.cat == C_HELD) folder = e.extra.empty() ? folder : e.extra;
        float tr = row.r - 78;
        g_cv.Text(Leaf(e.path), {row.l + 36, row.t + 5, tr - (hot ? 30 : 0), row.t + 22}, col::Text(), {12.5f});
        g_cv.Text(folder, {row.l + 36, row.t + 22, tr - (hot ? 30 : 0), row.t + 38}, col::Muted(), {11});
        if (hot) Btn(H_RECENTCOPY + idx, {tr - 28, row.t + 9, tr, row.t + 33}, L"", 0xE8C8, L"경로 복사", 1);
        g_cv.Text(ShortTime(e.time), {tr, row.t + 5, row.r - 6, row.t + 22}, col::Muted(), {11, DWRITE_FONT_WEIGHT_NORMAL, ui::Right});
        std::wstring ex = (e.cat == C_UP || e.cat == C_DOWN || e.cat == C_CLOUD) ? e.extra : L"";
        if (!ex.empty()) g_cv.Text(ex, {tr, row.t + 22, row.r - 6, row.t + 38}, Hex(0xFF6E7585), {10.5f, DWRITE_FONT_WEIGHT_NORMAL, ui::Right});
    }
    if (rows.empty()) g_cv.Text(L"아직 기록이 없습니다", r, col::Muted(), {12, DWRITE_FONT_WEIGHT_NORMAL, ui::Center});
    g_cv.PopClip();
}

// 1분 동안의 수 (현황 카드)
static void CountLastMinute(int64_t& down, int64_t& up, int64_t& retry, int64_t& err) {
    down = up = retry = err = 0;
    int64_t from = NowTs() - 60;
    for (auto& [ts, cat] : g_minute) {
        if (ts < from) continue;
        if (cat == C_DOWN) down++; else if (cat == C_UP) up++;
        else if (cat == C_WAIT || cat == C_CONFLICT) retry++; else if (cat == C_ERR) err++;
    }
}

// 동기화 줄: 상태 · [지금 동기화] · 잠시 멈춤 칩 · 연결 목록
static float BarHeight() { return 11 + 34 + 8 + (float)g_engines.size() * 24 + 9; }
static void DrawBar(Rect r, const Overall& o) {
    Card(r);
    Rect in{r.l + 11, r.t + 9, r.r - 11, r.b - 9};
    bool paused = AllPaused();   // 몇 작업만 멈췄으면 그 줄에만 표시
    Color ic = paused ? col::Hold() : o.offline ? col::Orange() : col::Muted();
    g_cv.Icon(paused ? 0xE769 : 0xE895, {in.l, in.t, in.l + 18, in.t + 34}, ic, 15);
    std::wstring title = paused ? L"동기화 멈춤" : L"동기화";
    std::wstring text;
    if (paused) text = (AnyPausedForever() ? std::wstring(L"다시 시작할 때까지") : ClockAfter(PausedLeft()) + L"까지") + L" 멈춤 · 그동안 바뀐 것은 다시 시작할 때 한꺼번에 맞춤";
    else if (o.offline) text = L"NAS에 연결할 수 없음 — 15초마다 다시 시도";
    else if (o.pend > 0) text = Fmt(L"맞출 것 %lld개 남음", o.pend);
    else {
        int sched = 0; for (auto& e : g_engines) if (e->cfg().everyHours != 0 || e->cfg().dailyAt >= 0) sched++;
        text = sched == 0 ? L"바뀌면 바로 맞춤" : sched == (int)g_engines.size() ? L"정한 때에 맞춤" : L"몇 작업은 정한 때에";
    }
    // 오른쪽: 평소에는 '⏸ 30분 1시간 3시간'(잠시 멈춤), 멈춰 있을 때만 [지금 동기화] (멈춤을 풀고 바로 맞춤)
    float right = in.r;
    if (paused) {
        float bw = BtnW(L"지금 동기화", 0xE768, 12, 9);
        Btn(H_RESUME, {in.r - bw, in.t + 4, in.r, in.t + 30}, L"지금 동기화", 0xE768, L"멈춤을 풀고 지금 바로 맞춥니다 (모든 연결)");
        right = in.r - bw - 8;
    } else {
        struct { int id, m; } chips[] = {{H_P180, 180}, {H_P60, 60}, {H_P30, 30}};   // 오른쪽부터
        float x = in.r;
        {   // [지금 동기화] 늘 보이게 — '지정 시간마다'·'매일'·'원할 때만' 작업도 지금 바로
            float bw = BtnW(L"지금 동기화", 0xE895, 11.5f, 9);
            Btn(H_SYNCNOW, {x - bw, in.t + 5, x, in.t + 29}, L"지금 동기화", 0xE895, L"모든 작업을 지금 바로 맞춥니다 ('지정 시간마다'·'매일'·'원할 때만' 작업도, PC·드라이브 유휴 조건과 상관없이)", 0, 11.5f);
            x -= bw + 10;
        }
        for (auto& c : chips) {
            std::wstring ct = MinText(c.m); float w = BtnW(ct, 0, 11.5f, 9);
            Btn(c.id, {x - w, in.t + 5, x, in.t + 29}, ct, 0, MinText(c.m) + L" 동안 모든 연결의 동기화를 잠시 멈춤 — 시간이 되면 저절로 다시 맞춤", 0, 11.5f);
            x -= w + 5;
        }
        g_cv.Icon(0xE769, {x - 20, in.t + 5, x, in.t + 29}, col::Muted(), 12);   // ⏸ 잠시 멈춤
        right = x - 26;
    }
    g_cv.Text(title, {in.l + 26, in.t, right, in.t + 17}, col::Text(), {12, DWRITE_FONT_WEIGHT_SEMI_BOLD});
    g_cv.Text(text, {in.l + 26, in.t + 17, right, in.t + 34}, col::Muted(), {10.5f});
    float y = in.t + 42;
    for (int i = 0; i < (int)g_engines.size(); i++) {
        Engine& e = *g_engines[i];
        int st = EngineState(e);
        Color dc = st == 0 ? col::Green() : st == 1 ? col::Blue() : st == 2 ? col::Hold() : st == 3 ? col::Red() : col::Orange();
        Rect row{in.l, y, in.r, y + 22};
        if (g_cv.hover == H_CONN + i) g_cv.Fill(row, col::White(0.06f), 6);
        g_cv.Dot(in.l + 9, y + 11, 3.5f, dc);
        std::wstring nm = W(e.cfg().name);
        float nw = g_cv.TextWidth(nm, {12, DWRITE_FONT_WEIGHT_SEMI_BOLD});
        g_cv.Text(nm, {in.l + 26, y, in.l + 26 + nw + 2, y + 22}, col::Text(), {12, DWRITE_FONT_WEIGHT_SEMI_BOLD});
        std::wstring s = StateText(st);
        if (st == 2) s = e.PausedForever() ? L"멈춤 · 다시 시작할 때까지" : L"멈춤 · " + ClockAfter(e.PausedLeftMs()) + L"까지";
        if (e.stats.pending > 0 && st == 1) s += Fmt(L" · %d개", (int)e.stats.pending);
        if (e.stats.waiting > 0) s += Fmt(L" · 기다림 %d", (int)e.stats.waiting);
        if (st == 0) {   // 맞춰진 채 기다리는 중: 다음에 맞출 때 / 조건 기다림
            if (int w = e.WaitingFor()) s = w == 1 ? L"PC 사용 중 · 기다림" : L"드라이브 바쁨 · 기다림";
            else if (e.cfg().everyHours < 0 && e.cfg().dailyAt < 0) s = L"맞춰짐 · 누를 때";
            else if (int64_t nx = e.NextPassMs()) {
                SYSTEMTIME u, lt, nowL; FILETIME ft; uint64_t v = ((uint64_t)(nx + 11644473600000LL)) * 10000ULL; ft.dwLowDateTime = (DWORD)v; ft.dwHighDateTime = (DWORD)(v >> 32);
                FileTimeToSystemTime(&ft, &u); SystemTimeToTzSpecificLocalTime(nullptr, &u, &lt); GetLocalTime(&nowL);
                s = lt.wDay == nowL.wDay ? Fmt(L"맞춰짐 · 다음 %02d:%02d", lt.wHour, lt.wMinute) : Fmt(L"맞춰짐 · 다음 %d/%d %02d:%02d", lt.wMonth, lt.wDay, lt.wHour, lt.wMinute);
            }
        }
        float sw = g_cv.TextWidth(s, {11}) + 4;
        // 동기화 방식: 모두 받기 / 요청 시 받기 (+ 항상 둘 폴더 수)
        std::wstring mode = !e.cfg().onDemand ? L"모두 받아 두기" : e.cfg().keepDirs.empty() ? L"필요할 때 받기" : Fmt(L"필요할 때 · 항상 %d", (int)e.cfg().keepDirs.size());
        float mw = 0;
        if (!mode.empty()) {
            mw = g_cv.TextWidth(mode, {10.5f}) + 14;
            Rect chip{in.l + 32 + nw, y + 3, in.l + 32 + nw + mw, y + 19};
            g_cv.Fill(chip, Hex(0x337FB2E5), 8);
            g_cv.Text(mode, chip, Hex(0xFF9CC7F0), {10.5f, DWRITE_FONT_WEIGHT_NORMAL, ui::Center});
            mw += 6;
        }
        float pbw = 48;   // 오른쪽 끝: 이 작업만 지금 동기화 [⟳] · 멈춤 [⏸] / 다시 시작 [▶]
        g_cv.Text(L"↔  " + e.cfg().localRoot, {in.l + 32 + nw + mw, y, in.r - pbw - sw - 6, y + 22}, col::Muted(), {11});
        g_cv.Text(s, {in.r - pbw - sw, y, in.r - pbw - 2, y + 22}, dc, {11, DWRITE_FONT_WEIGHT_NORMAL, ui::Right});
        std::wstring tip = L"NAS '" + nm + L"' ↔ " + e.cfg().localRoot;
        if (e.cfg().onDemand) {
            tip += L"\n필요할 때 받기: 목록만 두고 열 때 받음";
            if (!e.cfg().keepDirs.empty()) { tip += L"\n항상 이 PC에 둘 폴더:"; for (auto& k : e.cfg().keepDirs) tip += L"\n  · " + W(k); }
            if (e.cfg().autoFreeDays > 0) tip += Fmt(L"\n%d일 동안 안 연 파일은 자동으로 온라인 전용", e.cfg().autoFreeDays);
        } else tip += L"\n모두 받아 두기: 모든 파일을 이 PC에 둠";
        g_cv.AddHit(row, H_CONN + i, tip + L"\n누르면 PC 폴더를 엽니다 · 오른쪽 클릭: 이 작업만 멈춤");
        {
            Rect sb{in.r - pbw + 2, y + 1, in.r - 24, y + 21};
            bool shot = g_cv.hover == H_CONNSYNC + i;
            if (shot) g_cv.Fill(sb, col::White(0.17f), 6);
            g_cv.Icon(0xE895, sb, shot ? col::Text() : col::Muted(), 11);
            g_cv.AddHit(sb, H_CONNSYNC + i, L"이 작업만 지금 동기화 (정한 때·유휴 조건과 상관없이 바로)");
        }
        {
            Rect pb{in.r - 22, y + 1, in.r, y + 21};
            bool hot = g_cv.hover == H_CONNPAUSE + i;
            if (hot) g_cv.Fill(pb, col::White(0.17f), 6);
            g_cv.Icon(st == 2 ? 0xE768 : 0xE769, pb, st == 2 ? col::Hold() : (hot ? col::Text() : col::Muted()), 11);
            g_cv.AddHit(pb, H_CONNPAUSE + i, st == 2 ? L"이 작업을 다시 시작합니다 (그동안 바뀐 것을 맞춤)" : L"이 작업만 잠시 멈춥니다 (30분·1시간·3시간·다시 시작할 때까지). 다른 작업은 계속 맞춤");
        }
        y += 24;
    }
}

static void DrawStats(Rect r) {
    int64_t d, u, rt, er; CountLastMinute(d, u, rt, er);
    struct { int64_t v; const wchar_t* l; Color c; const wchar_t* tip; } s[] = {
        {d, L"↓ 받기 / 분", col::Green(), L"최근 1분 동안 NAS 에서 이 PC 로 받은 파일·폴더"},
        {u, L"↑ 올리기 / 분", col::Up(), L"최근 1분 동안 이 PC 에서 NAS 로 올린 파일·폴더"},
        {rt, L"기다림 / 분", col::Purple(), L"최근 1분 동안 다른 프로그램이 쓰는 중이거나 그사이 NAS 에서도 바뀌어서 잠시 미룬 것"},
        {er, L"오류 / 분", col::Red(), L"최근 1분 동안 난 오류 (30초 뒤 저절로 다시 시도)"}};
    float w = (r.w() - 18) / 4;
    for (int i = 0; i < 4; i++) {
        Rect c{r.l + i * (w + 6), r.t, r.l + i * (w + 6) + w, r.b};
        Card(c);
        g_cv.Text(Fmt(L"%lld", s[i].v), {c.l + 11, c.t + 7, c.r - 6, c.t + 31}, s[i].c, {18, DWRITE_FONT_WEIGHT_SEMI_BOLD});
        g_cv.Text(s[i].l, {c.l + 11, c.t + 31, c.r - 4, c.b - 6}, col::Muted(), {10.5f});
        g_cv.AddHit(c, 0, s[i].tip, false);
    }
}

// ---------- [지우기]·[되살리기]를 누른 뒤: 진행 막대 → 결과 카드 ----------
//   엔진마다 정한 묶음의 진행(Batch)을 모아 하나로. 끝난 뒤 90초 동안(또는 ✕ 전까지) 결과를 남김.
struct BatchView { bool any = false, active = false, del = true, onPC = false; int total = 0, done = 0, stuck = 0; int64_t bytes = 0; uint64_t end = 0; };
static std::map<const void*, bool> g_batchWas;   // 엔진마다 바로 전 '진행 중' (끝날 때 알림 한 번)
static BatchView GetBatch() {
    BatchView v; uint64_t now = GetTickCount64();
    for (auto& e : g_engines) {
        auto b = e->Batch();
        bool was = g_batchWas[e.get()];
        if (was && !b.active && b.total > 0)   // 방금 끝남 → 알림 영역에 한 번
            TrayBalloon(b.del ? L"지우기를 마쳤습니다" : L"되살리기를 마쳤습니다",
                        Fmt(L"%d개", b.total) + (b.bytes > 0 ? L" · " + SizeText(b.bytes) : L"") + L" — " + W(e->cfg().name) +
                        (b.del ? (b.onPC ? L"\nNAS 의 #recycle 에서 되살릴 수 있습니다." : L"\nPC 휴지통에서 되살릴 수 있습니다.") : L""), NIIF_INFO);
        g_batchWas[e.get()] = b.active;
        if (b.total == 0) continue;
        if (!b.active && now - b.end > 90000) continue;
        v.any = true; v.active |= b.active; v.del = b.del; v.onPC = b.onPC;
        v.total += b.total; v.done += b.done; v.stuck += b.stuck; v.bytes += b.bytes; v.end = std::max(v.end, b.end);
    }
    if (v.any) g_batchReqAt = 0;   // 엔진이 받았음
    else if (g_batchReqAt && now - g_batchReqAt < 30000) { v.any = true; v.active = true; v.del = g_batchReqDel; v.total = g_batchReqN; v.done = 0; }
    return v;
}
static float BatchHeight(const BatchView& v) { return !v.any ? 0.f : v.active ? (v.stuck ? 86.f : 66.f) : 72.f; }
static void DrawBatch(Rect r, const BatchView& v) {
    bool ok = !v.active;
    UINT32 edge = ok ? 0xFF2F6B4F : 0xFF3A5A8C, fill = ok ? 0xFF1C2A24 : 0xFF1C2433;
    g_cv.Fill(r, Hex(edge), 10);
    g_cv.Fill({r.l + 1, r.t + 1, r.r - 1, r.b - 1}, Hex(fill), 9);
    Rect in{r.l + 14, r.t + 10, r.r - 14, r.b - 10};
    std::wstring where = v.del ? (v.onPC ? L"NAS #recycle 로" : L"PC 휴지통으로") : (v.onPC ? L"PC에 다시 만듦" : L"NAS에 다시 올림");
    if (!ok) {
        g_cv.Icon(0xE895, {in.l, in.t, in.l + 16, in.t + 20}, Hex(0xFF8FB4FF), 13);
        g_cv.Text(Fmt(v.del ? L"%d개 지우는 중" : L"%d개 되살리는 중", v.total), {in.l + 22, in.t, in.r, in.t + 20}, col::Text(), {13, DWRITE_FONT_WEIGHT_SEMI_BOLD});
        g_cv.Text(Fmt(L"%d / %d", v.done, v.total) + L" · " + where, {in.l, in.t, in.r, in.t + 20}, Hex(0xFFAAB4C0), {11, DWRITE_FONT_WEIGHT_NORMAL, ui::Right});
        float by = in.t + 28, w = in.r - in.l;
        g_cv.Fill({in.l, by, in.r, by + 6}, Hex(0xFF2C3442), 3);
        float f = v.total ? std::min(1.f, (float)v.done / v.total) : 0.f;
        if (f > 0) g_cv.Fill({in.l, by, in.l + std::max(6.f, w * f), by + 6}, Hex(0xFF4C8DFF), 3);
        if (v.stuck) g_cv.Text(Fmt(L"⚠ %d개가 줄지 않습니다 — 쓰는 중이거나 잠긴 파일일 수 있어 계속 다시 해 봅니다", v.stuck),
                               {in.l, by + 14, in.r, by + 34}, Hex(0xFFFFB05C), {11, DWRITE_FONT_WEIGHT_NORMAL, ui::Left, false, true});
        return;
    }
    // 끝: ✅ 765개 지웠습니다 · 21 GB · 09:21  [휴지통 열기] [기록 보기] ✕
    SYSTEMTIME st; GetLocalTime(&st);
    int ago = (int)((GetTickCount64() - v.end) / 60000);
    std::wstring when = ago <= 0 ? L"방금" : Fmt(L"%d분 전", ago);
    g_cv.Icon(0xE73E, {in.l, in.t, in.l + 16, in.t + 20}, Hex(0xFF38D39F), 13);
    g_cv.Text(Fmt(v.del ? L"%d개 지웠습니다" : L"%d개 되살렸습니다", v.total) + (v.bytes > 0 ? L" · " + SizeText(v.bytes) : L"") + L" · " + when,
              {in.l + 22, in.t, in.r - 24, in.t + 20}, col::Text(), {13, DWRITE_FONT_WEIGHT_SEMI_BOLD, ui::Left, false, true});
    Btn(H_BATX, {in.r - 20, in.t, in.r, in.t + 20}, L"", 0xE711, L"닫기", 0, 10);
    g_cv.Text(v.del ? (v.onPC ? L"NAS 의 #recycle 에서 되살릴 수 있습니다" : L"PC 휴지통에서 되살릴 수 있습니다") : (v.onPC ? L"PC에 다시 만들었습니다" : L"NAS에 다시 올렸습니다"),
              {in.l + 22, in.t + 24, in.r, in.t + 44}, Hex(0xFF9FB8AA), {11});
    float bx = in.r;
    float w2 = BtnW(L"기록 보기", 0xE81C, 10.5f, 8); Btn(H_BATLOG, {bx - w2, in.t + 24, bx, in.t + 48}, L"기록 보기", 0xE81C, L"[기록] 탭에서 무엇을 했는지 봅니다", 0, 10.5f); bx -= w2 + 6;
    if (v.del && !v.onPC) { float w1 = BtnW(L"휴지통 열기", 0xE74D, 10.5f, 8); Btn(H_BATBIN, {bx - w1, in.t + 24, bx, in.t + 48}, L"휴지통 열기", 0xE74D, L"Windows 휴지통을 엽니다", 0, 10.5f); }
}
static void DrawNowTab(Rect r, const Overall& o) {
    float y = r.t;
    DrawStats({r.l, y, r.r, y + 56}); y += 64;
    float bh = BarHeight();
    DrawBar({r.l, y, r.r, y + bh}, o); y += bh + 10;
    { BatchView bv = GetBatch(); if (bv.any) { float h = BatchHeight(bv); DrawBatch({r.l, y, r.r, y + h}, bv); y += h + 10; } }
    // 삭제 확인이 필요할 때는 '지금' 칸을 빼고 그 자리를 묶음 목록에 씀 (창 높이는 그대로라 넘치면 아래 버튼이 잘림)
    if (o.held == 0) { float nh = NowHeight(o); DrawNow({r.l, y, r.r, y + nh}, o); y += nh + 10; }
    if (o.held > 0) {
        Overall oh = o;   // 창에 들어가는 만큼만 묶음을 보여 줌 (나머지는 [목록 보기])
        {   // 펼친 파일 목록은 남는 자리만큼 (묶음이 밀려나지 않게)
            kFilesPage = 0;
            float spare = r.b - y - 8 - HeldHeight(oh);
            kFilesPage = std::clamp((int)(spare / kFileH), 3, 10);
        }
        // 삭제 확인 중에는 '최근 작업' 칸보다 묶음을 먼저 다 보여 줌 (줄마다 고르므로 숨기면 못 고름)
        g_heldHidden.clear();
        while (oh.heldDirs.size() > 1 && HeldHeight(oh) > r.b - y - 8) {
            std::string leaf = oh.heldDirs.back().second.rel; leaf = leaf.substr(leaf.find_last_of('/') + 1);
            g_heldHidden = W(leaf) + (g_heldHidden.empty() ? L"" : L" · " + g_heldHidden);
            oh.heldDirs.pop_back();
        }
        float hh = HeldHeight(oh); DrawHeld({r.l, y, r.r, y + hh}, oh); y += hh + 10;
    }
    RefreshStuckView(o, false);
    if (!g_stuckView.empty()) { float sh = StuckHeight(); DrawStuck({r.l, y, r.r, y + sh}); y += sh + 10; }
    if (y + 60 > r.b) return;   // 삭제 확인 칸이 자리를 다 쓰면 '최근 작업'은 빼 둠 (기록 탭에서 볼 수 있음)
    g_cv.Text(L"최근 작업", {r.l + 2, y, r.r, y + 20}, col::Text(), {12.5f, DWRITE_FONT_WEIGHT_SEMI_BOLD});
    g_cv.Text(L"두 번 눌러 열기 · 오른쪽 클릭 메뉴", {r.l, y, r.r, y + 20}, col::Muted(), {10.5f, DWRITE_FONT_WEIGHT_NORMAL, ui::Right});
    y += 24;
    DrawRecent({r.l - 6, y, r.r + 6, r.b});
}

// ---------- 요약 탭 ----------
struct SumData {
    int mins = 0; int64_t since = 0, at = 0; size_t lines = 0;
    int64_t n[10] = {};
    int64_t bytesUp = 0, bytesDown = 0;
    std::vector<std::pair<int64_t, int64_t>> buckets;   // (올림, 받음)
    struct Row { std::wstring name, path, note; int64_t count; Color c; };
    std::vector<Row> folders, errors, conflicts;
};
static SumData g_sum;
static int64_t ParseBytes(const std::wstring& x) {   // "200 MB" → 바이트
    wchar_t* e = nullptr; double v = wcstod(x.c_str(), &e);
    if (!e || e == x.c_str()) return 0;
    std::wstring u = e; while (!u.empty() && u[0] == L' ') u.erase(0, 1);
    double m = u == L"KB" ? 1024 : u == L"MB" ? 1048576 : u == L"GB" ? 1073741824.0 : u == L"TB" ? 1099511627776.0 : 1;
    return (int64_t)(v * m);
}
static std::wstring TopFolder(const std::wstring& p, int n) {
    std::wstring o; int k = 0;
    for (size_t i = 0; i < p.size() && k < n; ) {
        size_t j = p.find(L'/', i);
        if (j == std::wstring::npos) break;   // 파일 이름 앞까지만
        if (!o.empty()) o += L"/";
        o += p.substr(i, j - i); k++; i = j + 1;
    }
    return o;
}
static void ComputeSummary(int mins) {
    SumData s; s.mins = mins; s.at = NowTs(); s.since = s.at - mins * 60;
    const int NB = 12; s.buckets.assign(NB, {0, 0});
    std::map<std::wstring, std::pair<int64_t, std::wstring>> folders, errs;
    std::map<std::wstring, std::pair<int64_t, std::wstring>> confl;
    auto lines = ReadLines(ActPath());
    for (size_t k = lines.size(); k-- > 0;) {
        std::vector<std::wstring> c; SplitTabs(W(lines[k]), c, 5);
        if (c.size() < 5) continue;
        int64_t ts = TsOf(c[0]);
        if (ts < s.since) break;
        s.lines++;
        int cat = Classify(c[2]);
        s.n[cat]++;
        if (cat == C_UP || cat == C_DOWN) {
            int b = (int)std::clamp<int64_t>((ts - s.since) * NB / std::max(1, mins * 60), 0, NB - 1);
            (cat == C_UP ? s.buckets[b].first : s.buckets[b].second)++;
            (cat == C_UP ? s.bytesUp : s.bytesDown) += ParseBytes(c[4]);
            std::wstring f = c[1] + L" › " + (TopFolder(c[3], 2).empty() ? L"(맨 위)" : TopFolder(c[3], 2));
            auto& v = folders[f]; v.first++; v.second = LocalPathOf(c[1], TopFolder(c[3], 2));
        }
        if (cat == C_ERR) { auto& v = errs[c[1] + L"|" + c[3]]; v.first++; v.second = c[2] + (c[4].empty() ? L"" : L" — " + c[4]); }
        if (cat == C_CONFLICT) { auto& v = confl[c[1] + L"|" + c[3]]; v.first++; v.second = c[4]; }
    }
    auto top = [](auto& m, size_t n) {
        std::vector<std::pair<std::wstring, std::pair<int64_t, std::wstring>>> v(m.begin(), m.end());
        std::sort(v.begin(), v.end(), [](auto& a, auto& b) { return a.second.first > b.second.first; });
        if (v.size() > n) v.resize(n);
        return v;
    };
    for (auto& [k, v] : top(folders, 6)) s.folders.push_back({k, v.second, L"", v.first, col::Up()});
    for (auto& [k, v] : top(errs, 5)) { auto bar = k.find(L'|'); s.errors.push_back({Leaf(k.substr(bar + 1)), LocalPathOf(k.substr(0, bar), k.substr(bar + 1)), v.second, v.first, col::Red()}); }
    for (auto& [k, v] : top(confl, 4)) { auto bar = k.find(L'|'); s.conflicts.push_back({Leaf(k.substr(bar + 1)), LocalPathOf(k.substr(0, bar), k.substr(bar + 1)), v.second, v.first, col::Orange()}); }
    g_sum = std::move(s);
}
static void DrawSumList(float& y, Rect r, const wchar_t* title, const std::vector<SumData::Row>& rows, int64_t maxv, bool bars) {
    if (rows.empty()) return;
    g_cv.Text(title, {r.l + 2, y, r.r, y + 20}, col::Text(), {12.5f, DWRITE_FONT_WEIGHT_SEMI_BOLD}); y += 24;
    for (auto& row : rows) {
        int idx = (int)g_sumPaths.size(); g_sumPaths.push_back(row.path);
        Rect rr{r.l - 6, y, r.r + 6, y + (row.note.empty() ? 30.f : 40.f)};
        if (g_cv.hover == H_SUMROW + idx) g_cv.Fill(rr, col::White(0.07f), 8);
        g_cv.AddHit(rr, H_SUMROW + idx, row.path + L"\n두 번 누르면 열기 · 오른쪽 클릭 메뉴", false);
        std::wstring cnt = Fmt(L"%lld", row.count);
        float cw = g_cv.TextWidth(cnt, {12, DWRITE_FONT_WEIGHT_SEMI_BOLD}) + 4;
        if (bars && maxv > 0) {
            float f = (float)row.count / maxv;
            g_cv.Fill({r.l, y + 22, r.l + (r.w() - cw - 10) * f, y + 25}, Alpha(row.c, 0.6f), 1.5f);
        }
        g_cv.Text(row.name, {r.l, y + 2, r.r - cw - 10, y + 20}, col::Text(), {12});
        g_cv.Text(cnt, {r.r - cw, y + 2, r.r, y + 20}, row.c, {12, DWRITE_FONT_WEIGHT_SEMI_BOLD, ui::Right});
        if (!row.note.empty()) g_cv.Text(row.note, {r.l, y + 20, r.r, y + 36}, col::Muted(), {10.5f});
        y += rr.h() + 2;
    }
    y += 8;
}
static void DrawSumTab(Rect r) {
    g_sumPaths.clear();
    float y = r.t, x = r.l;
    int ms[] = {10, 30, 60, 360};
    g_cv.Text(L"최근", {x, y, x + 34, y + 26}, col::Muted(), {11.5f}); x += 34;
    for (int i = 0; i < 4; i++) {
        std::wstring t = MinText(ms[i]); float w = BtnW(t, 0, 11.5f, 11);
        Btn(H_SUMCHIP + i, {x, y, x + w, y + 26}, t, 0, L"최근 " + t + L" 동안의 활동을 모아 봅니다", g_sumMins == ms[i] ? 2 : 0, 11.5f);
        x += w + 6;
    }
    Btn(H_SUMREF, {r.r - 30, y, r.r, y + 26}, L"", 0xE72C, L"다시 계산", 1);
    y += 34;
    if (g_sum.mins != g_sumMins || NowTs() - g_sum.at > 30) ComputeSummary(g_sumMins);
    SYSTEMTIME st; FILETIME ft; uint64_t v = (uint64_t)g_sum.since * 10000000ULL;
    ft.dwLowDateTime = (DWORD)v; ft.dwHighDateTime = (DWORD)(v >> 32); FileTimeToSystemTime(&ft, &st);
    g_cv.Text(Fmt(L"최근 %s (%02d:%02d 이후) · 활동 %zu건 · 올림 %s · 받음 %s", MinText(g_sumMins).c_str(), st.wHour, st.wMinute, g_sum.lines,
                  SizeText(g_sum.bytesUp).c_str(), SizeText(g_sum.bytesDown).c_str()), {r.l, y, r.r, y + 16}, col::Muted(), {10.5f});
    y += 24;
    struct { int c; const wchar_t* l; } cards[] = {{C_DOWN, L"↓ 받음"}, {C_UP, L"↑ 올림"}, {C_ERR, L"오류"}, {C_CONFLICT, L"충돌 사본"}, {C_DEL, L"휴지통으로"}, {C_MOVE, L"이름 바꿈·옮김"}};
    float w = (r.w() - 12) / 3;
    for (int i = 0; i < 6; i++) {
        Rect c{r.l + (i % 3) * (w + 6), y + (i / 3) * 62, r.l + (i % 3) * (w + 6) + w, y + (i / 3) * 62 + 56};
        Card(c);
        g_cv.Text(Fmt(L"%lld", g_sum.n[cards[i].c]), {c.l + 11, c.t + 7, c.r - 6, c.t + 31}, CatColor(cards[i].c), {18, DWRITE_FONT_WEIGHT_SEMI_BOLD});
        g_cv.Text(cards[i].l, {c.l + 11, c.t + 31, c.r - 4, c.b - 6}, col::Muted(), {10.5f});
    }
    y += 130;
    // 시간대별 막대 (올림 파랑 · 받음 초록)
    Rect ch{r.l, y, r.r, y + 64};
    Card(ch);
    int64_t mx = 1; for (auto& b : g_sum.buckets) mx = std::max(mx, b.first + b.second);
    float bw = (ch.w() - 24) / g_sum.buckets.size();
    for (size_t i = 0; i < g_sum.buckets.size(); i++) {
        float bx = ch.l + 12 + i * bw, base = ch.b - 18, hmax = ch.h() - 30;
        float hu = hmax * g_sum.buckets[i].first / mx, hd = hmax * g_sum.buckets[i].second / mx;
        if (hd > 0) g_cv.Fill({bx + 2, base - hd, bx + bw - 2, base}, Alpha(col::Green(), 0.8f), 2);
        if (hu > 0) g_cv.Fill({bx + 2, base - hd - hu, bx + bw - 2, base - hd}, Alpha(col::Up(), 0.8f), 2);
    }
    g_cv.Text(L"시간대별 · 파랑 올림 / 초록 받음", {ch.l + 12, ch.b - 17, ch.r - 12, ch.b - 3}, col::Muted(), {10});
    y += 74;
    int64_t fm = g_sum.folders.empty() ? 1 : g_sum.folders[0].count;
    g_cv.PushClip(r);
    DrawSumList(y, r, L"가장 많이 움직인 폴더", g_sum.folders, fm, true);
    DrawSumList(y, r, L"오류가 난 곳", g_sum.errors, 0, false);
    DrawSumList(y, r, L"충돌 사본을 만든 파일", g_sum.conflicts, 0, false);
    if (g_sum.lines == 0) g_cv.Text(L"이 기간에는 활동이 없습니다", {r.l, y, r.r, y + 30}, col::Muted(), {12, DWRITE_FONT_WEIGHT_NORMAL, ui::Center});
    g_cv.PopClip();
}

// ---------- 웹드라이브 탭: 등록된 웹드라이브를 붙이고 떼기 ----------
static bool IsCloudConn(const Conn& c) { return c.name.rfind("~rc:", 0) == 0; }   // 구글 드라이브·원드라이브 (rclone)
static int WebState(const Conn& c, std::wstring& st, Color& sc, int& up) {   // 0 끊김 · 1 붙이는 중 · 2 붙어 있음 · 3 NAS 연결 안 됨
    up = 0;
    for (auto& w : g_webdrives) if (w->cfg().name == c.name) {
        if (!w->Mounted()) { bool on = w->Online() || IsCloudConn(c); st = w->Online() ? L"붙이는 중" : IsCloudConn(c) ? L"붙이는 중" : L"NAS 연결 안 됨"; sc = on ? col::Blue() : col::Red(); return on ? 1 : 3; }
        if (!w->Online()) { st = L"붙어 있음 · NAS 연결 안 됨"; sc = col::Red(); return 3; }
        up = w->Uploading();
        st = up ? Fmt(L"올리는 중 %d개", up) : L"붙어 있음"; sc = up ? col::Blue() : col::Green(); return 2;
    }
    st = L"끊김"; sc = col::Muted(); return 0;
}
// ---------- 구글 드라이브 · 원드라이브 (rclone) ----------
#define WM_APP_CLOUD (WM_APP + 41)
static std::string g_cloudPick;      // 드라이브 문자를 고르는 중인 종류 (drive / onedrive)
static std::string g_cloudBusy;      // 브라우저에서 로그인 중인 종류
static std::string CloudType(const Conn& c) { size_t a = c.name.find(':', 4); return a == std::string::npos ? "" : c.name.substr(4, a - 4); }
static const wchar_t* CloudName(const std::string& t) { return t == "drive" ? L"Google Drive" : t == "onedrive" ? L"OneDrive" : L"클라우드"; }
static Color CloudColor(const std::string& t) { return t == "drive" ? Hex(0xFF34A853) : Hex(0xFF2B88D8); }
struct CloudDone { std::string type, remote, err; wchar_t letter; bool ok; };
// 고른 문자로: 브라우저 로그인 (rclone config create) → 끝나면 WM_APP_CLOUD
static void CloudLogin(std::string type, wchar_t letter) {   // 값으로 받음: 팝업은 g_cloudPick 을 넘기는데 아래에서 그걸 비움
    std::string base = type == "drive" ? "gdrive" : "onedrive", remote = base;
    for (int k = 2;; k++) {
        bool used = false;
        for (auto& c : g_cfg.conns) if (IsCloudConn(c) && c.name.substr(c.name.find(':', 4) + 1) == remote) used = true;
        if (!used) break;
        remote = base + std::to_string(k);
    }
    g_cloudPick.clear(); g_cloudBusy = type;
    if (g_pop) InvalidateRect(g_pop, nullptr, FALSE);
    std::thread([type, remote, letter] {
        auto* d = new CloudDone{type, remote, "", letter, false};
        d->ok = RcloneCreate(remote, type, &d->err);
        if (!PostMessageW(g_main, WM_APP_CLOUD, 0, (LPARAM)d)) delete d;
    }).detach();
}
static void OnCloudDone(CloudDone* d) {
    g_cloudBusy.clear();
    if (d->ok) {
        Conn c; c.name = "~rc:" + d->type + ":" + d->remote; c.web = true; c.mount = std::wstring(1, d->letter) + L":"; c.label = CloudName(d->type);
        g_cfg.conns.push_back(c);
        SaveCfg();
        StartWebDrive(g_cfg.conns.back());
        AddAlert(A_SETTINGS, std::wstring(CloudName(d->type)) + L" 로그인 · 웹드라이브로 붙임", c.mount);
    } else {
        AddAlert(A_ERROR, std::wstring(CloudName(d->type)) + L" 연결 못 함", W(d->err));
        MessageBoxW(g_pop ? g_pop : g_main, (std::wstring(CloudName(d->type)) + L"에 연결하지 못했습니다.\n\n" + W(d->err)).c_str(), L"Mydrive", MB_ICONWARNING | MB_TOPMOST);
    }
    if (g_pop) InvalidateRect(g_pop, nullptr, FALSE);
}
static void CloudRemove(int i) {
    if (i < 0 || i >= (int)g_cfg.conns.size() || !IsCloudConn(g_cfg.conns[i])) return;
    Conn c = g_cfg.conns[i];
    std::wstring m = std::wstring(CloudName(CloudType(c))) + L" (" + WebMount(c) + L")을 목록에서 뺍니다.\n클라우드의 파일은 그대로 있고, 이 PC에 남은 로그인 정보만 지웁니다.\n\n뺄까요?";
    if (MessageBoxW(g_pop, m.c_str(), L"Mydrive", MB_OKCANCEL | MB_ICONQUESTION | MB_TOPMOST) != IDOK) return;
    auto it = std::find_if(g_webdrives.begin(), g_webdrives.end(), [&](auto& w) { return w->cfg().name == c.name; });
    if (it != g_webdrives.end()) { SetCursor(LoadCursorW(nullptr, IDC_WAIT)); (*it)->Stop(); g_webdrives.erase(it); }
    g_cfg.conns.erase(g_cfg.conns.begin() + i);
    SaveCfg();
    std::string remote = c.name.substr(c.name.find(':', 4) + 1);
    std::thread([remote] { RcloneDelete(remote); }).detach();
    AddAlert(A_SETTINGS, std::wstring(CloudName(CloudType(c))) + L" 뺌", WebMount(c));
}

static void DrawWebTab(Rect r) {
    // 머리: 설명 + [＋ Google Drive] [＋ OneDrive] [＋ NAS 폴더]
    Rect hd{r.l, r.t, r.r, r.t + 100};
    Card(hd);
    g_cv.Icon(0xEDA2, {hd.l + 14, hd.t + 10, hd.l + 34, hd.t + 30}, col::Purple(), 15);
    g_cv.Text(L"웹드라이브", {hd.l + 42, hd.t + 9, hd.r - 12, hd.t + 28}, col::Text(), {12.5f, DWRITE_FONT_WEIGHT_SEMI_BOLD});
    g_cv.Text(L"PC에 파일을 두지 않고 NAS·클라우드를 드라이브로 붙입니다", {hd.l + 42, hd.t + 28, hd.r - 12, hd.t + 44}, col::Muted(), {10.5f});
    g_cv.Text(L"끊어도 NAS·클라우드의 파일은 그대로입니다", {hd.l + 42, hd.t + 44, hd.r - 12, hd.t + 60}, col::Muted(), {10.5f});
    {
        float bx = hd.l + 14, by = hd.t + 66;
        auto add = [&](int id, const wchar_t* t, int glyph, const wchar_t* tip, int res = 0) {
            float w = BtnW(t, glyph, 11.5f, 12);
            Btn(id, {bx, by, bx + w, by + 26}, t, glyph, tip, 0, 11.5f, res);
            bx += w + 6;
        };
        add(H_CLOUDADD + 0, L"Google Drive", 0xE753, L"구글 계정으로 로그인해 구글 드라이브를 드라이브 문자로 붙입니다 (문자는 다음에 고름)", 302);
        add(H_CLOUDADD + 1, L"OneDrive", 0xE753, L"마이크로소프트 계정으로 로그인해 원드라이브를 드라이브 문자로 붙입니다 (문자는 다음에 고름)", 303);
        add(H_WEBADD, L"NAS 폴더", 0xE710, L"설정을 열어 NAS 폴더를 웹드라이브로 새로 등록합니다 (NAS 폴더 · 드라이브 문자)");
    }
    float y = hd.b + 10;
    if (!g_cloudPick.empty()) {   // 드라이브 문자 고르기
        std::wstring used; for (auto& c : g_cfg.conns) if (c.web && c.mount.size() == 2) used += (wchar_t)towupper(c.mount[0]);
        std::wstring fl; for (wchar_t ch : FreeDriveLetters()) if (used.find(ch) == std::wstring::npos) fl += ch;
        int perRow = std::max(1, (int)((r.w() - 28) / 40));
        int rows = ((int)fl.size() + perRow - 1) / perRow;
        Rect pr{r.l, y, r.r, y + 52 + rows * 38.f};
        g_cv.Fill(pr, Hex(0x262B88D8), 10); g_cv.Stroke(pr, Hex(0x662B88D8), 10);
        g_cv.Text(std::wstring(CloudName(g_cloudPick)) + L"을 붙일 드라이브 문자를 고르세요", {pr.l + 14, pr.t + 10, pr.r - 80, pr.t + 30}, col::Text(), {12, DWRITE_FONT_WEIGHT_SEMI_BOLD});
        Btn(H_LETTERX, {pr.r - 72, pr.t + 8, pr.r - 12, pr.t + 32}, L"취소", 0, L"고르지 않고 닫습니다", 0, 11);
        for (size_t k = 0; k < fl.size(); k++) {
            float cx = pr.l + 14 + (k % perRow) * 40.f, cy = pr.t + 42 + (k / perRow) * 38.f;
            Btn(H_LETTER + (fl[k] - L'A'), {cx, cy, cx + 34, cy + 30}, std::wstring(1, fl[k]) + L":", 0, std::wstring(1, fl[k]) + L": 로 붙이기 — 누르면 브라우저에서 로그인", 0, 12);
        }
        y = pr.b + 10;
    } else if (!g_cloudBusy.empty()) {   // 로그인 기다림
        Rect br{r.l, y, r.r, y + 54};
        g_cv.Fill(br, Hex(0x262B88D8), 10);
        g_cv.Icon(0xE895, {br.l + 12, br.t, br.l + 32, br.b}, col::Blue(), 14);
        g_cv.Text(std::wstring(CloudName(g_cloudBusy)) + L" — 브라우저에서 로그인하고 허용해 주세요", {br.l + 40, br.t + 9, br.r - 10, br.t + 28}, col::Text(), {12, DWRITE_FONT_WEIGHT_SEMI_BOLD});
        g_cv.Text(L"끝나면 저절로 드라이브로 붙습니다 (처음에는 rclone 을 받느라 조금 걸림)", {br.l + 40, br.t + 28, br.r - 10, br.t + 46}, col::Muted(), {11});
        y = br.b + 10;
    }
    if (!WinFspInstalled()) {
        Rect wr{r.l, y, r.r, y + 40};
        g_cv.Fill(wr, Hex(0x33F5B448), 9);
        g_cv.Icon(0xE7BA, {wr.l + 12, wr.t, wr.l + 30, wr.b}, col::Orange(), 13);
        g_cv.Text(L"WinFsp가 깔려 있지 않아 웹드라이브를 붙일 수 없습니다. 설정 → 웹드라이브 작업에서 설치하세요.", {wr.l + 36, wr.t + 4, wr.r - 10, wr.b - 4}, col::Text(), {11});
        y = wr.b + 10;
    }
    int n = 0;
    for (int i = 0; i < (int)g_cfg.conns.size(); i++) {
        const Conn& c = g_cfg.conns[i];
        if (!c.web) continue;
        n++;
        std::wstring st; Color sc; int up = 0;
        int s = WebState(c, st, sc, up);
        Rect cd{r.l, y, r.r, y + 60};
        Card(cd);
        bool on = s != 0;
        std::wstring where = WebMount(c);
        // 왼쪽: 서비스 그림 + 드라이브 문자 (RaiDrive 처럼)
        Rect ic{cd.l + 10, cd.t + 10, cd.l + 50, cd.t + 50};
        Color tint = IsCloudConn(c) ? CloudColor(CloudType(c)) : c.name.rfind("~phone:", 0) == 0 ? col::Purple() : col::Blue();
        bool cloud = IsCloudConn(c);
        g_cv.Fill(ic, cloud ? col::White(on ? 0.10f : 0.05f) : on ? Color{tint.r, tint.g, tint.b, 0.22f} : col::White(0.06f), 9);
        if (cloud) g_cv.ResIcon(CloudType(c) == "drive" ? 302 : 303, {ic.l + 10, ic.t + 3, ic.r - 10, ic.t + 23}, on ? 1.f : 0.4f);   // 서비스 그림(색 그대로)
        else g_cv.Icon(c.name.rfind("~phone:", 0) == 0 ? 0xE8EA : 0xEDA2, {ic.l, ic.t + 2, ic.r, ic.t + 24}, on ? tint : col::Muted(), 15);
        g_cv.Text(where.size() <= 3 ? where : L"폴더", {ic.l, ic.t + 23, ic.r, ic.b - 2}, on ? col::Text() : col::Muted(), {10.5f, DWRITE_FONT_WEIGHT_SEMI_BOLD, ui::Center});
        // 가운데: 이름 / 어디 ↔ 어디 · 상태
        std::wstring nm = c.label.empty() ? W(c.name) : c.label;
        g_cv.Text(nm, {cd.l + 60, cd.t + 10, cd.r - 140, cd.t + 30}, on ? col::Text() : col::Sub(), {12.5f, DWRITE_FONT_WEIGHT_SEMI_BOLD});
        std::wstring src = IsCloudConn(c) ? std::wstring(CloudName(CloudType(c))) : c.name.rfind("~phone:", 0) == 0 ? L"휴대폰 " + W(c.name.substr(7)) : L"NAS '" + W(c.name) + L"'";
        float sw2 = g_cv.TextWidth(st, {11}) + 4;
        g_cv.Text(src + L" ↔ " + where, {cd.l + 60, cd.t + 31, cd.r - 14 - sw2 - 18, cd.t + 50}, col::Muted(), {11});
        g_cv.Dot(cd.r - 14 - sw2 - 8, cd.t + 41, 3, sc);
        g_cv.Text(st, {cd.r - 14 - sw2, cd.t + 31, cd.r - 14, cd.t + 50}, sc, {11});
        // 오른쪽 위: [열기 아이콘] [빼기 아이콘] [켜기·끄기 스위치]
        Rect sw{cd.r - 58, cd.t + 9, cd.r - 14, cd.t + 31};
        bool hov = g_cv.hover == H_WEBTOG + i;
        g_cv.Fill(sw, on ? (hov ? Hex(0xFF4A7FE8) : Hex(0xFF3B6FD8)) : (hov ? col::White(0.22f) : col::White(0.14f)), 11);
        g_cv.Dot(on ? sw.r - 11 : sw.l + 11, (sw.t + sw.b) / 2, 8, col::White(s == 1 ? 0.6f : 1));
        g_cv.AddHit(sw, H_WEBTOG + i,
            on ? (up ? L"끄기 — 드라이브를 뗍니다. 지금 올리는 파일은 다 올린 뒤에 뗍니다. 파일은 그대로입니다." : L"끄기 — 드라이브를 뗍니다. 고치던 파일은 올린 뒤 뗍니다. 파일은 그대로입니다.")
               : L"켜기 — 드라이브를 다시 붙입니다 (1~2초 뒤 탐색기에 보임)");
        float bx = sw.l - 6;
        if (s == 2) { Btn(H_WEBOPEN + i, {bx - 28, cd.t + 6, bx, cd.t + 34}, L"", 0xE838, L"탐색기에서 " + where + L" 열기", 1); bx -= 32; }
        if (IsCloudConn(c) && s == 0) { Btn(H_WEBDEL + i, {bx - 28, cd.t + 6, bx, cd.t + 34}, L"", 0xE74D, L"목록에서 뺍니다. 클라우드의 파일은 그대로이고, 이 PC의 로그인 정보만 지웁니다.", 1); bx -= 32; }
        y = cd.b + 8;
    }
    if (!n) {
        Rect er{r.l, y + 20, r.r, y + 80};
        g_cv.Text(L"등록된 웹드라이브가 없습니다", {er.l, er.t, er.r, er.t + 22}, col::Text(), {12.5f, DWRITE_FONT_WEIGHT_NORMAL, ui::Center});
        g_cv.Text(L"[추가]를 눌러 설정에서 작업을 만들고, 받는 방식을 '웹드라이브처럼 사용'으로 고르세요", {er.l, er.t + 24, er.r, er.t + 44}, col::Muted(), {11, DWRITE_FONT_WEIGHT_NORMAL, ui::Center});
    }
}
// 웹드라이브 하나 붙이기·떼기 (설정 창의 [연결] / [연결 끊기]와 같음 — 바로 저장)
static void WebToggle(int i) {
    if (i < 0 || i >= (int)g_cfg.conns.size() || !g_cfg.conns[i].web) return;
    Conn& c = g_cfg.conns[i];
    auto it = std::find_if(g_webdrives.begin(), g_webdrives.end(), [&](auto& w) { return w->cfg().name == c.name; });
    if (it != g_webdrives.end()) {
        SetCursor(LoadCursorW(nullptr, IDC_WAIT));
        (*it)->Stop();   // 고치던 파일은 올리고 떼어 냄
        g_webdrives.erase(it);
        c.off = true;
        AddAlert(A_SETTINGS, L"웹드라이브 '" + W(c.name) + L"' 연결 끊음", WebMount(c));
    } else {
        if (!WinFspInstalled()) { MessageBoxW(g_pop, L"WinFsp가 깔려 있지 않아 붙일 수 없습니다.\n설정 → 웹드라이브 작업에서 WinFsp를 설치하세요.", L"Mydrive", MB_ICONINFORMATION | MB_TOPMOST); return; }
        c.off = false;
        StartWebDrive(c);
        AddAlert(A_SETTINGS, L"웹드라이브 '" + W(c.name) + L"' 연결", WebMount(c));
    }
    SaveCfg();
}

// ---------- 휴대폰 알아보기: 휴대폰 Mydrive 에서 'PC 에서 이 휴대폰 열기'를 켜면 알림 → 누르면 연결 ----------
//   10초마다 NAS 에 휴대폰 목록을 물어봄 (다른 스레드). 새로 켜진 휴대폰이 아직 붙어 있지 않으면 알림을 띄움
#define WM_APP_PHONES (WM_APP + 40)
static std::set<std::string> g_phonesOn;          // 지난번에 켜져 있던 휴대폰
static bool g_phonesFirst = true, g_phonesAsking = false;
static uint64_t g_phonesAt = 0;
static json g_phoneDirect = json::object();         // 휴대폰마다 바로 연결 {addr, key} (켜진 회차를 알아보는 데 씀)
static std::map<std::string, int> g_phoneMiss;      // 켜졌다는데 답이 없던 횟수 (2번이면 꺼진 것으로)
static void Popup_Show(int tab);
static int PhoneConn(const std::string& name) {
    for (int i = 0; i < (int)g_cfg.conns.size(); i++) if (g_cfg.conns[i].web && g_cfg.conns[i].name == "~phone:" + name) return i;
    return -1;
}
static bool WebRunning(const std::string& cname) {
    return std::any_of(g_webdrives.begin(), g_webdrives.end(), [&](auto& w) { return w->cfg().name == cname; });
}
static void PhonesTick() {
    uint64_t now = GetTickCount64();
    if (g_phonesAsking || g_cfg.token.empty() || (g_phonesAt && now - g_phonesAt < 10000)) return;
    g_phonesAt = now; g_phonesAsking = true;
    std::wstring server = ActiveServer(); std::string token = g_cfg.token;
    json known = g_phoneDirect;   // 휴대폰마다 지난번 바로 연결 {addr, key}
    std::thread([server, token, known] {
        Http http(server, token);
        Resp r = http.Req(L"GET", "/v1/phones", {}, nullptr, 10);
        json out = {{"phones", nullptr}, {"direct", json::object()}, {"alive", json::object()}};
        json ph = r.ok() ? json::parse(r.body, nullptr, false) : json();
        if (ph.is_array()) {
            out["phones"] = ph;
            // NAS 는 휴대폰을 끄고 90초가 지나야 꺼졌다고 봄 → 켜졌다는 휴대폰에 직접 물어봐 정말 켜져 있는지 확인
            //   1) 지난번 바로 연결 주소에 ping (2초): 되면 켜져 있음, 열쇠가 그대로면 같은 회차
            //   2) 안 되면 NAS 를 거쳐 맨 위 목록 (8초): 답하면 켜져 있음 + 새 회차(열쇠)·주소, 답이 없으면 꺼짐
            for (auto& x : ph) if (x.value("online", false)) {
                std::string n = x.value("name", std::string());
                bool alive = false;
                if (known.contains(n) && known[n].is_object()) {
                    std::string addr = known[n].value("addr", std::string()), key = known[n].value("key", std::string());
                    if (!addr.empty()) {
                        Http d(W("http://" + addr), key);
                        if (d.Req(L"GET", "/v1/ping", {}, nullptr, 2).ok()) { alive = true; out["direct"][n] = known[n]; }
                    }
                }
                if (!alive) {
                    Resp l = http.Req(L"GET", "/v1/list", {{"root", "~phone:" + n}, {"path", ""}}, nullptr, 8);
                    json lj = l.ok() ? json::parse(l.body, nullptr, false) : json();
                    if (lj.is_object()) {
                        alive = true;
                        if (lj.contains("direct") && lj["direct"].is_object()) out["direct"][n] = lj["direct"];
                    }
                }
                out["alive"][n] = alive;
            }
        }
        auto* s = new std::string(ph.is_array() ? out.dump() : "");
        if (!PostMessageW(g_main, WM_APP_PHONES, 0, (LPARAM)s)) delete s;
    }).detach();
}
// 휴대폰 웹드라이브 붙이기: 있으면 그 작업을 켜고, 없으면 새로 만듦 (빈 드라이브 문자 — P 를 먼저). 붙였으면 true
static bool AttachPhone(const std::string& name) {
    int i = PhoneConn(name);
    if (i >= 0 && WebRunning(g_cfg.conns[i].name)) return false;
    if (!WinFspInstalled()) return false;
    if (i < 0) {
        std::wstring fl = FreeDriveLetters();
        if (fl.empty()) return false;
        wchar_t letter = fl.find(L'P') != std::wstring::npos ? L'P' : fl[0];
        Conn c; c.name = "~phone:" + name; c.web = true; c.mount = std::wstring(1, letter) + L":";
        g_cfg.conns.push_back(c);
        i = (int)g_cfg.conns.size() - 1;
    }
    Conn& c = g_cfg.conns[i];
    c.off = false;
    SaveCfg();
    StartWebDrive(c);
    AddAlert(A_SETTINGS, L"휴대폰 '" + W(name) + L"' 이 켜져 웹드라이브로 붙임", WebMount(c));
    TrayBalloon(L"Mydrive · 휴대폰 '" + W(name) + L"' 연결", WebMount(c) + L" 드라이브로 붙였습니다. 눌러서 열기", NIIF_INFO, WebMount(c) + L"\\");
    return true;
}
// 휴대폰이 꺼지면 그 드라이브를 뗌 (설정은 그대로 — 다시 켜지면 저절로 붙음)
static void DetachPhone(const std::string& name) {
    int i = PhoneConn(name);
    if (i < 0) return;
    auto it = std::find_if(g_webdrives.begin(), g_webdrives.end(), [&](auto& w) { return w->cfg().name == g_cfg.conns[i].name; });
    if (it == g_webdrives.end()) return;
    std::shared_ptr<WebDrive> w = *it;
    g_webdrives.erase(it);
    std::thread([w] { w->Stop(); }).detach();   // 꺼진 휴대폰에 걸린 요청이 끝날 때까지 기다릴 수 있어 따로 (창이 멈추지 않게)
    AddAlert(A_SETTINGS, L"휴대폰 '" + W(name) + L"' 이 꺼져 웹드라이브를 뗌", WebMount(g_cfg.conns[i]));
}
static void ConnectPhone(const std::string& name) { AttachPhone(name); Popup_Show(3); }
// 휴대폰에서 'PC 에서 이 휴대폰 열기'를 켜면 저절로 붙이고, 끄면 저절로 뗌
//   PC 에서 [연결 끊기]로 떼어 둔 것은 켜져 있는 동안 다시 붙이지 않음 — 휴대폰에서 끄고 다시 켜면 다시 붙음
static std::map<std::string, std::string> g_phoneSess;   // 휴대폰마다 지난번 회차 (바로 연결 열쇠)
static void OnPhones(const std::string& body) {
    g_phonesAsking = false;
    json all = json::parse(body, nullptr, false);
    if (!all.is_object() || !all["phones"].is_array()) return;
    json& j = all["phones"];
    std::set<std::string> on;
    for (auto& x : j) if (x.value("online", false)) {
        std::string n = x.value("name", std::string());
        if (n.empty()) continue;
        bool alive = all["alive"].value(n, false);
        int& miss = g_phoneMiss[n];
        miss = alive ? 0 : miss + 1;
        if (alive || (miss < 2 && g_phonesOn.count(n))) on.insert(n);   // 한 번 답이 없는 것은 봐줌 (잠깐 끊김)
    }
    for (auto& n : on) {
        std::string ss;
        if (all["direct"].contains(n) && all["direct"][n].is_object()) { g_phoneDirect[n] = all["direct"][n]; ss = all["direct"][n].value("key", std::string()); }
        std::string& prev = g_phoneSess[n];
        bool again = !ss.empty() && !prev.empty() && ss != prev;   // 끄고 금방 다시 켬
        bool fresh = !g_phonesOn.count(n) || again;                 // 새로 켜짐 (앱을 막 켰을 때 켜져 있던 것도)
        if (!ss.empty()) prev = ss;
        int i = PhoneConn(n);
        if (fresh && i >= 0 && WebRunning(g_cfg.conns[i].name)) {   // 이미 붙어 있음: 켜졌다고만 알림
            if (!g_phonesFirst) TrayBalloon(L"Mydrive · 휴대폰 '" + W(n) + L"' 켜짐", WebMount(g_cfg.conns[i]) + L" 드라이브에서 열 수 있습니다. 눌러서 열기", NIIF_INFO, WebMount(g_cfg.conns[i]) + L"\\");
            continue;
        }
        if (fresh || (i >= 0 && !g_cfg.conns[i].off)) AttachPhone(n);
    }
    for (auto& n : g_phonesOn) if (!on.count(n)) DetachPhone(n);
    if (g_phonesFirst)   // 앱을 막 켰을 때: 꺼져 있는 휴대폰의 드라이브는 붙여 두지 않음
        for (auto& c : std::vector<Conn>(g_cfg.conns)) if (c.web && c.name.rfind("~phone:", 0) == 0 && !on.count(c.name.substr(7))) DetachPhone(c.name.substr(7));
    g_phonesOn = on; g_phonesFirst = false;
}

// ---------- 기록 탭 ----------
static void DrawLogTab(Rect r) {
    float y = r.t, x = r.l;
    const wchar_t* fl[] = {L"전체", L"막힘·오류", L"삭제·충돌", L"그 밖"};
    const wchar_t* ft[] = {L"모든 알림과 한 일", L"막힘·풀림·오류·연결 끊김·강제 종료", L"대량 삭제 보류·확인, 충돌", L"멈춤·다시 시작·설정·시작"};
    for (int i = 0; i < 4; i++) {
        float w = BtnW(fl[i], 0, 11.5f, 11);
        Btn(H_LOGF + i, {x, y, x + w, y + 26}, fl[i], 0, ft[i], g_logFilter == i ? 2 : 0, 11.5f);
        x += w + 6;
    }
    float ow = BtnW(L"파일로 열기", 0xE8A7, 11.5f, 10);
    Btn(H_LOGOPEN, {r.r - ow, y, r.r, y + 26}, L"파일로 열기", 0xE8A7, L"알림 기록 파일 전체를 메모장으로 엽니다", 0, 11.5f);
    y += 36;
    Rect lr{r.l - 6, y, r.r + 6, r.b};
    g_rcLog = lr;
    g_logPaths.clear();
    std::vector<const Alert*> sel;
    for (auto& a : g_alerts) if (g_logFilter == 0 || AlertGroup(a.kind) == g_logFilter) sel.push_back(&a);
    const float rh = 50;
    g_scrollLog = std::clamp(g_scrollLog, 0.f, std::max(0.f, sel.size() * rh - lr.h()));
    g_cv.PushClip(lr);
    for (int i = (int)(g_scrollLog / rh); i < (int)sel.size(); i++) {
        float yy = lr.t + i * rh - g_scrollLog;
        if (yy > lr.b) break;
        const Alert& a = *sel[i];
        int idx = (int)g_logPaths.size(); g_logPaths.push_back(a.path);
        Rect row{lr.l, yy, lr.r, yy + rh - 2};
        if (g_cv.hover == H_LOGROW + idx) g_cv.Fill(row, col::White(0.07f), 8);
        g_cv.AddHit(row, H_LOGROW + idx, a.msg + (a.path.empty() ? L"" : L"\n" + a.path), false);
        float gy = a.path.empty() ? row.t + (rh - 2 - 22) / 2 : row.t + 4;
        g_cv.Icon(AlertGlyph(a.kind), {row.l + 6, gy, row.l + 30, gy + 22}, AlertColor(a.kind), 13);
        float my = a.path.empty() ? row.t + (rh - 2 - 18) / 2 : row.t + 5;
        g_cv.Text(a.msg, {row.l + 36, my, row.r - 84, my + 18}, col::Text(), {12});
        if (!a.path.empty()) g_cv.Text(a.path, {row.l + 36, row.t + 24, row.r - 10, row.t + 40}, col::Muted(), {11});
        g_cv.Text(ShortTime(a.time), {row.r - 84, my, row.r - 8, my + 18}, col::Muted(), {11, DWRITE_FONT_WEIGHT_NORMAL, ui::Right});
    }
    if (sel.empty()) g_cv.Text(L"해당하는 기록이 없습니다", lr, col::Muted(), {12, DWRITE_FONT_WEIGHT_NORMAL, ui::Center});
    g_cv.PopClip();
}

// ---------- 아이콘 뜻 ----------
static void DrawLegend(Rect r) {
    g_cv.Fill(r, Hex(0xFF1B1E25), 12); g_cv.Stroke(r, col::White(0.12f), 12);
    Rect in = r.inset(16, 14);
    g_cv.Text(L"아이콘 뜻", {in.l, in.t, in.r, in.t + 20}, col::Text(), {13, DWRITE_FONT_WEIGHT_SEMI_BOLD});
    float y = in.t + 30;
    struct { bool tray; uint32_t c; wchar_t g; const wchar_t* t; } rows[] = {
        {true, 0xFF10B981, 0xE73E, L"트레이 초록 — 모두 맞춰져 있음 (대기)"},
        {true, 0xFF3B82F6, 0xE895, L"트레이 파랑 — 맞추는 중"},
        {true, 0xFFEF4444, 0xE7BA, L"트레이 빨강 — 막힘 (1분 넘게 잡혀 있거나 계속 실패) · 대량 삭제 확인 필요"},
        {true, 0xFFF59E0B, 0xE871, L"트레이 주황 — NAS 에 연결할 수 없음"},
        {true, 0xFF8B5CF6, 0xE769, L"트레이 보라 — 잠시 멈춤"},
    };
    for (auto& rw : rows) {
        g_cv.Dot(in.l + 10, y + 11, 9, Hex(rw.c)); g_cv.Icon(rw.g, {in.l + 1, y + 2, in.l + 19, y + 20}, col::White(1), 10);
        g_cv.Text(rw.t, {in.l + 28, y, in.r, y + 22}, col::Sub(), {11.5f}); y += 26;
    }
    y += 6;
    for (int c : {C_UP, C_DOWN, C_MOVE, C_DEL, C_CONFLICT, C_WAIT, C_ERR}) {
        g_cv.Icon(CatGlyph(c), {in.l, y, in.l + 20, y + 22}, CatColor(c), 14);
        g_cv.Text(CatName(c), {in.l + 28, y, in.r, y + 22}, col::Sub(), {11.5f}); y += 25;
    }
    y += 6;
    g_cv.Text(L"목록 줄: 두 번 누르면 탐색기에서 보기 · 오른쪽 클릭하면 경로 복사·폴더 열기", {in.l, y, in.r, y + 34}, col::Muted(), {11, DWRITE_FONT_WEIGHT_NORMAL, ui::Left, true, true});
    g_cv.AddHit(r, H_LEGEND, L"", false);
}

// ---------- 그리기 ----------
static void Render() {
    Overall o = GetOverall();
    g_cv.Begin(Hex(0xFF1B1E25));
    float WW = g_cv.W(), HH = g_cv.H();
    g_cv.Gradient({0, 0, WW, HH}, Hex(0xFF1F232B), Hex(0xFF15171D), 0, false);
    Rect c{18, 15, WW - 18, HH - 14};
    // 머리줄
    g_rcHeader = {0, 0, WW, 64};
    Rect tile{c.l, c.t, c.l + 36, c.t + 36};
    bool tileHot = g_cv.hover == H_RESCAN;
    g_cv.Gradient(tile, Hex(tileHot ? 0xFF6FA3FF : 0xFF4F8CFF), Hex(tileHot ? 0xFFA07CFA : 0xFF8B5CF6), 10, true);
    g_cv.Icon(g_rescanning ? 0xE72C : 0xE895, tile, col::White(1), 17);
    g_cv.AddHit(tile, H_RESCAN, g_rescanning ? L"NAS 다시 확인하는 중…" : L"NAS 다시 확인 — File Station 등으로 NAS에서 바꾼 것을 지금 바로 찾아 맞춥니다 (평소에는 바로 알지만, 폴더가 아주 많으면 일부는 15분마다 확인)", true);
    g_cv.Text(L"Mydrive", {c.l + 48, c.t, c.r - 200, c.t + 20}, col::Text(), {15.5f, DWRITE_FONT_WEIGHT_SEMI_BOLD});
    g_cv.Text(L"NAS " + ServerHost() + Fmt(L" · 연결 %d개", (int)g_engines.size()), {c.l + 48, c.t + 20, c.r - 200, c.t + 36}, col::Muted(), {11});
    float bx = c.r;
    struct { int id; wchar_t g; const wchar_t* tip; } hb[] = {
        {H_CLOSE, 0xE8BB, L"닫기 (트레이에서 계속 동기화)"},
        {H_PIN, (wchar_t)(g_pinned ? 0xE841 : 0xE718), L"창 고정 — 다른 곳을 눌러도 닫히지 않음"},
        {H_HELP, 0xE897, L"아이콘 뜻 보기"},
        {H_SET, 0xE713, L"설정 — 연결, 동기화 규칙, 속도"}};
    for (auto& b : hb) { bx -= 28; Btn(b.id, {bx, c.t + 5, bx + 26, c.t + 31}, L"", b.g, b.tip, b.id == H_PIN && g_pinned ? 2 : 1); bx -= 2; }
    float pw = g_cv.TextWidth(o.text, {11.5f, DWRITE_FONT_WEIGHT_SEMI_BOLD}) + 33;
    Rect pill{bx - 6 - pw, c.t + 7, bx - 6, c.t + 29};
    g_cv.Fill(pill, Alpha(o.color, 0.14f), 11);
    g_cv.Dot(pill.l + 13, pill.t + 11, 3.5f, o.color);
    g_cv.Text(o.text, {pill.l + 22, pill.t, pill.r - 6, pill.b}, o.color, {11.5f, DWRITE_FONT_WEIGHT_SEMI_BOLD});
    // 탭
    Rect tb{c.l, c.t + 50, c.r, c.t + 50 + 36};
    g_cv.Fill(tb, col::White(0.078f), 10);
    const wchar_t* tn[] = {L"현황", L"요약", L"기록", L"웹드라이브"}; wchar_t tg[] = {0xE9D9, 0xE9D2, 0xE81C, 0xEDA2};
    float tw = (tb.w() - 6) / 4;
    for (int i = 0; i < 4; i++) {
        Rect t{tb.l + 3 + i * tw, tb.t + 3, tb.l + 3 + (i + 1) * tw, tb.b - 3};
        bool sel = g_tab == i, hot = g_cv.hover == H_TAB0 + i;
        if (sel) g_cv.Fill(t, Hex(0x2E5B9BFF), 7); else if (hot) g_cv.Fill(t, col::White(0.07f), 7);
        Color fg = sel ? col::Text() : col::Muted();
        std::wstring lbl = tn[i];
        if (i == 2) { int n = 0; for (auto& a : g_alerts) if (TsOf(a.time) > NowTs() - 3600 && AlertGroup(a.kind) == 1) n++; if (n) lbl += Fmt(L" %d", n); }
        if (i == 3) { int on = 0; for (auto& w : g_webdrives) if (w->Mounted()) on++; if (on) lbl += Fmt(L" %d", on); }   // 붙어 있는 수
        float lw = g_cv.TextWidth(lbl, {12.5f}) + 19;
        float x = t.l + (t.w() - lw) / 2;
        g_cv.Icon(tg[i], {x, t.t, x + 13, t.b}, fg, 12);
        g_cv.Text(lbl, {x + 19, t.t, t.r, t.b}, fg, {12.5f});
        g_cv.AddHit(t, H_TAB0 + i);
    }
    Rect body{c.l, tb.b + 12, c.r, c.b - 22};
    if (g_tab == 0) DrawNowTab(body, o); else if (g_tab == 1) DrawSumTab(body); else if (g_tab == 2) DrawLogTab(body); else DrawWebTab(body);
    std::wstring foot = g_tab == 0 ? L"↑ PC → NAS    ↓ NAS → PC" : g_tab == 1 ? L"Mydrive 활동 기록(activity.log)으로 계산" : g_tab == 2 ? L"Mydrive 가 알린 것 · 한 일" : L"연결·끊기는 바로 저장되어 다음에 켤 때도 그대로";
    g_cv.Text(foot, {c.l, c.b - 18, c.r, c.b}, col::Muted(), {10.5f});
    if (g_legend) DrawLegend({c.l + 4, tb.t, c.r - 4, std::min(c.b - 24, tb.t + 418)});
    g_cv.End();
}

// ---------- 창 보이기 ----------
static void OpenSettings();
static void Popup_Show(int tab = -1) {
    if (tab >= 0) g_tab = tab;
    RECT wa; SystemParametersInfoW(SPI_GETWORKAREA, 0, &wa, 0);
    UINT dpi = GetDpiForWindow(g_pop); float s = dpi / 96.f;
    int w = (int)(490 * s), h = std::min((int)(760 * s), (int)(wa.bottom - wa.top - 16 * s));
    SetWindowPos(g_pop, HWND_TOPMOST, wa.right - w - (int)(12 * s), wa.bottom - h - (int)(12 * s), w, h, SWP_SHOWWINDOW);
    g_cv.Resize();
    SetForegroundWindow(g_pop);
    InvalidateRect(g_pop, nullptr, FALSE);
}
static void Popup_Hide() { g_hiddenAt = GetTickCount64(); ShowWindow(g_pop, SW_HIDE); }
static void Popup_Toggle() {
    if (IsWindowVisible(g_pop)) Popup_Hide();
    else if (GetTickCount64() - g_hiddenAt > 400) Popup_Show();   // 트레이를 눌러 닫힌 직후의 같은 클릭은 무시
}

static bool ConfirmKill(const std::wstring& name, DWORD pid) {
    std::wstring m = L"'" + name + Fmt(L"' (프로세스 %u) 을(를) 강제로 끌까요?\n\n그 프로그램에서 저장하지 않은 내용은 사라집니다.\n가능하면 그 프로그램에서 직접 저장하고 닫는 것이 안전합니다.", pid);
    return MessageBoxW(g_pop, m.c_str(), L"Mydrive · 강제 종료", MB_YESNO | MB_ICONWARNING | MB_DEFBUTTON2 | MB_TOPMOST) == IDYES;
}
static void KillHolder(int k, int j) {
    if (k >= (int)g_stuckView.size() || j >= (int)g_stuckView[k].holders.size()) return;
    Holder h = g_stuckView[k].holders[j];
    if (!ConfirmKill(h.name, h.pid)) return;
    HANDLE p = OpenProcess(PROCESS_TERMINATE | PROCESS_QUERY_LIMITED_INFORMATION, FALSE, h.pid);
    if (!p) { MessageBoxW(g_pop, L"끌 수 없습니다 (권한이 없거나 이미 꺼짐).", L"Mydrive", MB_ICONINFORMATION); return; }
    FILETIME c, e, k2, u;
    bool same = GetProcessTimes(p, &c, &e, &k2, &u) && CompareFileTime(&c, &h.start) == 0;   // 같은 번호의 다른 프로그램이 아닌지
    if (same && TerminateProcess(p, 1)) AddAlert(A_KILL, L"'" + h.name + L"' 을(를) 강제 종료함", g_stuckView[k].abs);
    else if (!same) MessageBoxW(g_pop, L"그 프로그램은 이미 다시 시작되었거나 꺼졌습니다. [다시 찾기]를 누르세요.", L"Mydrive", MB_ICONINFORMATION);
    CloseHandle(p);
    for (auto& eng : g_engines) eng->Kick();
    g_stuckViewAt = 0;
}
// 작업 하나: 멈춤 시간 고르기 (오른쪽 끝 [⏸] 또는 줄 오른쪽 클릭)
static void ConnMenu(int i, bool withPath) {
    if (i < 0 || i >= (int)g_engines.size()) return;
    Engine& e = *g_engines[i];
    HMENU m = CreatePopupMenu();
    AppendMenuW(m, MF_STRING, 15, L"이 작업만 지금 동기화");
    AppendMenuW(m, MF_SEPARATOR, 0, nullptr);
    if (e.Paused()) AppendMenuW(m, MF_STRING, 10, L"이 작업 다시 시작");
    else {
        AppendMenuW(m, MF_STRING, 11, L"이 작업만 30분 멈춤");
        AppendMenuW(m, MF_STRING, 12, L"이 작업만 1시간 멈춤");
        AppendMenuW(m, MF_STRING, 13, L"이 작업만 3시간 멈춤");
        AppendMenuW(m, MF_STRING, 14, L"이 작업만 다시 시작할 때까지 멈춤");
    }
    if (withPath) {
        AppendMenuW(m, MF_SEPARATOR, 0, nullptr);
        AppendMenuW(m, MF_STRING, 1, L"PC 폴더 열기");
        AppendMenuW(m, MF_STRING, 2, L"경로 복사");
    }
    POINT pt; GetCursorPos(&pt);
    int c = TrackPopupMenu(m, TPM_RETURNCMD | TPM_RIGHTBUTTON, pt.x, pt.y, 0, g_pop, nullptr);
    DestroyMenu(m);
    if (c == 15) { if (e.Paused()) PauseConn(i, 0); e.ClearCanceled(); e.RunNow(); }
    else if (c == 10) PauseConn(i, 0);
    else if (c == 11) PauseConn(i, 30);
    else if (c == 12) PauseConn(i, 60);
    else if (c == 13) PauseConn(i, 180);
    else if (c == 14) PauseConn(i, -1);
    else if (c == 1) ShellExecuteW(g_pop, L"open", e.cfg().localRoot.c_str(), nullptr, nullptr, SW_SHOWNORMAL);
    else if (c == 2) CopyText(e.cfg().localRoot);
    if (c) Popup_Invalidate();
}
static void PathMenu(const std::wstring& path) {
    if (path.empty()) return;
    HMENU m = CreatePopupMenu();
    AppendMenuW(m, MF_STRING, 1, L"탐색기에서 보기");
    AppendMenuW(m, MF_STRING, 2, L"경로 복사");
    AppendMenuW(m, MF_STRING, 3, L"이 파일·폴더 열기");
    POINT pt; GetCursorPos(&pt);
    int c = TrackPopupMenu(m, TPM_RETURNCMD | TPM_RIGHTBUTTON, pt.x, pt.y, 0, g_pop, nullptr);
    DestroyMenu(m);
    if (c == 1) RevealInExplorer(path);
    else if (c == 2) CopyText(path);
    else if (c == 3) ShellExecuteW(g_pop, L"open", path.c_str(), nullptr, nullptr, SW_SHOWNORMAL);
}
static const std::wstring* PathOfHit(int id) {
    if (id >= H_RECENTCOPY && id - H_RECENTCOPY < (int)g_recentPaths.size()) return &g_recentPaths[id - H_RECENTCOPY];
    if (id >= H_RECENT && id - H_RECENT < (int)g_recentPaths.size() && id < H_RECENTCOPY) return &g_recentPaths[id - H_RECENT];
    if (id >= H_SUMROW && id - H_SUMROW < (int)g_sumPaths.size() && id < H_LOGROW) return &g_sumPaths[id - H_SUMROW];
    if (id >= H_XFER && id - H_XFER < (int)g_xferPaths.size()) return &g_xferPaths[id - H_XFER];
    if (id >= H_LOGROW && id - H_LOGROW < (int)g_logPaths.size() && id < H_XFER) return &g_logPaths[id - H_LOGROW];
    return nullptr;
}
static void OnClick(int id) {
    if (id == H_CLOSE) { Popup_Hide(); return; }
    if (id == H_PIN) g_pinned = !g_pinned;
    else if (id == H_HELP) g_legend = !g_legend;
    else if (id == H_LEGEND) g_legend = false;
    else if (id == H_SET) OpenSettings();
    else if (id >= H_TAB0 && id <= H_TAB3) { g_tab = id - H_TAB0; g_legend = false; }
    else if (id == H_WEBADD) OpenSettings();
    else if (id == H_CLOUDADD || id == H_CLOUDADD + 1) {
        if (!g_cloudBusy.empty()) { MessageBoxW(g_pop, L"다른 클라우드 로그인을 기다리는 중입니다. 브라우저에서 마치거나 잠시 뒤 다시 해 주세요.", L"Mydrive", MB_ICONINFORMATION | MB_TOPMOST); return; }
        if (!WinFspInstalled()) { MessageBoxW(g_pop, L"WinFsp가 깔려 있지 않아 드라이브로 붙일 수 없습니다.\n설정 → 웹드라이브 작업에서 WinFsp를 설치하세요.", L"Mydrive", MB_ICONINFORMATION | MB_TOPMOST); return; }
        g_cloudPick = id == H_CLOUDADD ? "drive" : "onedrive";
    }
    else if (id == H_LETTERX) g_cloudPick.clear();
    else if (id >= H_LETTER && id < H_LETTER + 26 && !g_cloudPick.empty()) CloudLogin(g_cloudPick, (wchar_t)(L'A' + id - H_LETTER));
    else if (id >= H_WEBDEL && id < H_WEBDEL + 100) CloudRemove(id - H_WEBDEL);
    else if (id >= H_WEBTOG && id < H_WEBTOG + 100) WebToggle(id - H_WEBTOG);
    else if (id >= H_WEBOPEN && id < H_WEBOPEN + 100 && id - H_WEBOPEN < (int)g_cfg.conns.size()) {
        std::wstring m = WebMount(g_cfg.conns[id - H_WEBOPEN]);
        if (m.size() == 2 && m[1] == L':') m += L"\\";
        ShellExecuteW(nullptr, L"open", m.c_str(), nullptr, nullptr, SW_SHOWNORMAL);
    }
    else if (id == H_SYNCNOW || id == H_RESUME) SyncNow();
    else if (id == H_RESCAN) RescanNow();
    else if (id == H_P30) PauseAll(30); else if (id == H_P60) PauseAll(60); else if (id == H_P180) PauseAll(180);
    else if (id == H_NOWOPEN && !g_lastFile.empty()) RevealInExplorer(LocalPathOf(g_lastConn, g_lastFile));
    else if (id == H_NOWCOPY && !g_lastFile.empty()) CopyText(LocalPathOf(g_lastConn, g_lastFile));
    else if (id >= H_XCANCEL && id < H_XCANCEL + 100 && id - H_XCANCEL < (int)g_xferRefs.size()) {
        auto& ref = g_xferRefs[id - H_XCANCEL];
        if (ref.first >= 0 && ref.first < (int)g_engines.size()) g_engines[ref.first]->CancelTransfer(ref.second);
    }
    else if (id == H_HELDMOVED) {
        int n = 0; for (auto& e : g_engines) { int mv = e->HeldMoved(nullptr); if (mv > 0) { e->ConfirmMoved(); n += mv; } }
        if (n) AddAlert(A_CONFIRM, Fmt(L"대량 삭제 중 %d개를 다른 동기화 작업으로 옮긴 것으로 처리 — 옛 자리는 휴지통으로", n));
    }
    else if (id == H_HELDLIST) {
        // 창은 늘 맨 위라 메모장이 그 뒤에 숨었음 → 잠깐 맨 위를 풀고(다시 열 때 되돌아감) 메모장이 앞으로 오게 허락
        SetWindowPos(g_pop, HWND_NOTOPMOST, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE);
        AllowSetForegroundWindow(ASFW_ANY);
        int opened = 0; std::wstring miss;
        for (auto& e : g_engines) if (e->stats.heldDeletes > 0 || g_heldDemo) {
            std::wstring f = e->HeldFile();
            if (GetFileAttributesW(f.c_str()) == INVALID_FILE_ATTRIBUTES) { miss += L"\n" + f; continue; }
            if ((INT_PTR)ShellExecuteW(nullptr, L"open", L"notepad.exe", (L"\"" + f + L"\"").c_str(), nullptr, SW_SHOWNORMAL) > 32) opened++;
            if (g_heldDemo) break;
        }
        if (!opened) MessageBoxW(g_pop, (L"목록 파일을 아직 만들지 못했습니다. 잠시 뒤(1분 안에) 다시 눌러 주세요." + miss).c_str(), L"Mydrive", MB_ICONINFORMATION);
    }
    else if (id == H_RESTOREDEL) {
        int64_t held = 0; for (auto& e : g_engines) held += e->stats.heldDeletes;
        for (auto& e : g_engines) if (e->stats.heldDeletes > 0) e->RestoreMassDelete();
        AddAlert(A_CONFIRM, Fmt(L"대량 삭제 %lld개를 지우지 않고 되살림", held));
    }
    else if (id == H_CONFIRMDEL) {
        int64_t held = 0; for (auto& e : g_engines) held += e->stats.heldDeletes;
        std::wstring main = Fmt(L"한쪽에서 %lld개가 한꺼번에 사라졌습니다", held);
        TASKDIALOG_BUTTON btns[] = {
            {101, L"되살리기 (권장)\n직접 지운 적이 없다면: 아무것도 지우지 않고, 사라진 쪽에 다시 만듭니다."},
            {102, L"반대쪽에서도 지우기\n직접 지운 게 맞다면: PC는 휴지통으로, NAS는 #recycle 폴더로 옮깁니다 (나중에 되살릴 수 있음)."}};
        TASKDIALOGCONFIG tc{sizeof tc};
        tc.hwndParent = g_pop; tc.dwFlags = TDF_USE_COMMAND_LINKS | TDF_ALLOW_DIALOG_CANCELLATION | TDF_POSITION_RELATIVE_TO_WINDOW;
        tc.pszWindowTitle = L"Mydrive · 대량 삭제 확인"; tc.pszMainIcon = TD_WARNING_ICON;
        tc.pszMainInstruction = main.c_str();
        tc.pszContent = L"지우기 전에 멈춰 두었습니다. 탐색기 연동을 다시 등록하거나 폴더를 옮기면, 지우지 않았는데도 이렇게 보일 수 있습니다.";
        tc.pButtons = btns; tc.cButtons = 2; tc.nDefaultButton = 101; tc.dwCommonButtons = TDCBF_CANCEL_BUTTON;
        int btn = 0;
        if (SUCCEEDED(TaskDialogIndirect(&tc, &btn, nullptr, nullptr))) {
            if (btn == 101) {
                for (auto& e : g_engines) if (e->stats.heldDeletes > 0) e->RestoreMassDelete();
                AddAlert(A_CONFIRM, Fmt(L"대량 삭제 %lld개를 지우지 않고 되살림", held));
            } else if (btn == 102) {
                for (auto& e : g_engines) if (e->stats.heldDeletes > 0) e->ConfirmMassDelete();
                AddAlert(A_CONFIRM, Fmt(L"대량 삭제 %lld개를 확인함 — 반대쪽에서도 지움", held));
            }
        }
    }
    else if (id >= H_SUMCHIP && id < H_SUMCHIP + 4) { int ms[] = {10, 30, 60, 360}; g_sumMins = ms[id - H_SUMCHIP]; }
    else if (id == H_SUMREF) g_sum.at = 0;
    else if (id >= H_LOGF && id < H_LOGF + 4) { g_logFilter = id - H_LOGF; g_scrollLog = 0; }
    else if (id == H_LOGOPEN) ShellExecuteW(g_pop, L"open", L"notepad.exe", (L"\"" + AlertPath() + L"\"").c_str(), nullptr, SW_SHOWNORMAL);
    else if (id >= H_CONNSYNC && id < H_CONNSYNC + 100 && id - H_CONNSYNC < (int)g_engines.size()) {
        int k = id - H_CONNSYNC;
        if (g_engines[k]->Paused()) PauseConn(k, 0);
        g_engines[k]->ClearCanceled(); g_engines[k]->RunNow();
    }
    else if (id >= H_CONNPAUSE && id < H_CONNPAUSE + 100 && id - H_CONNPAUSE < (int)g_engines.size()) {
        int k = id - H_CONNPAUSE;
        if (g_engines[k]->Paused()) PauseConn(k, 0); else ConnMenu(k, false);
    }
    else if (id >= H_HCARD && id < H_HCARD + 6) {   // 카드 단추: 그 카드 전부를 바로
        int card = (id - H_HCARD) / 2; bool del = (id - H_HCARD) % 2 == 0;
        Overall o = GetOverall(); HeldCard c[3]; HeldCards(o, c);
        if (del && card == HK_UNK && !HeldAskUnknown(c[HK_UNK].n)) return;
        int64_t n = 0;
        for (int k : c[card].lineDir) if (k < (int)o.heldDirs.size()) n += HeldDoLine(o, c, card, k, del);
        AddAlert(A_CONFIRM, Fmt(del ? L"%lld개 지움 — 남아 있던 쪽에서도 지웠습니다" : L"%lld개 되살림 — 사라진 쪽에 다시 만듭니다", n) + (g_heldDemo ? L" (화면 시험: 실제로는 안 함)" : L""));
        g_heldOpen.clear();
    }
    else if (id >= H_HLINE && id < H_HLINE + 20 && (id - H_HLINE) / 2 < (int)g_hlineAt.size()) {   // 묶음 단추: 그 묶음만 바로
        bool del = (id - H_HLINE) % 2 == 0;
        Overall o = GetOverall(); HeldCard c[3]; HeldCards(o, c);
        auto [card, k] = g_hlineAt[(id - H_HLINE) / 2];
        if (k < (int)o.heldDirs.size()) {
            if (del && card == HK_UNK && !HeldAskUnknown(HeldLineN(o, card, k))) return;
            int64_t n = HeldDoLine(o, c, card, k, del);
            AddAlert(A_CONFIRM, Fmt(del ? L"%lld개 지움: " : L"%lld개 되살림: ", n) + HeldShort(o.heldDirs[k].second, o.heldDirs[k].first) + (g_heldDemo ? L" (화면 시험)" : L""));
            if (g_heldOpen == HeldLineKey(o, k) + L"#" + std::to_wstring(card)) g_heldOpen.clear();
        }
    }
    else if (id >= H_HEXP && id < H_HEXP + 20 && id - H_HEXP < (int)g_hlineAt.size()) {   // ▸ 파일 펼치기 / 접기
        Overall o = GetOverall();
        auto [card, k] = g_hlineAt[id - H_HEXP];
        if (k < (int)o.heldDirs.size()) {
            std::wstring lk = HeldLineKey(o, k) + L"#" + std::to_wstring(card);
            if (g_heldOpen == lk) { g_heldOpen.clear(); g_heldFiles.clear(); g_heldFilesN = 0; }
            else { g_heldOpen = lk; g_heldPage = 0; HeldLoadFiles(o, card, k); }
        }
    }
    else if (id == H_HPAGE || id == H_HPAGE + 1) {
        g_heldPage = std::clamp(g_heldPage + (id == H_HPAGE ? -1 : 1), 0, std::max(0, (g_heldFilesN - 1) / std::max(1, kFilesPage)));
    }
    else if (id >= H_HFILE && id < H_HFILE + 20 && !g_heldOpen.empty()) {   // 파일 단추: 그 파일만 바로
        bool del = (id - H_HFILE) % 2 == 0;
        int f = g_heldPage * kFilesPage + (id - H_HFILE) / 2;
        if (f < g_heldFilesN) {
            Overall o = GetOverall();
            Engine::HeldItem h = g_heldFiles[f];
            for (auto& [card, k] : g_hlineAt) {
                if (k >= (int)o.heldDirs.size() || HeldLineKey(o, k) + L"#" + std::to_wstring(card) != g_heldOpen) continue;
                int ci = o.heldDirs[k].first;
                if (!g_heldDemo && ci < (int)g_engines.size()) { if (del) g_engines[ci]->ConfirmPaths({{h.p, h.lostOnPC}}); else g_engines[ci]->RestorePaths({{h.p, h.lostOnPC}}); }
                break;
            }
            g_heldFiles.erase(g_heldFiles.begin() + f); g_heldFilesN--;   // 목록에서 바로 뺌 (엔진은 다음 번에 처리)
            AddAlert(A_CONFIRM, std::wstring(del ? L"지움: " : L"되살림: ") + W(h.p.substr(h.p.find_last_of('/') + 1)) + (g_heldDemo ? L" (화면 시험)" : L""));
        }
    }
    else if (id == H_HAPPLY) {
        Overall o = GetOverall();
        if (o.heldDirs.size() > g_heldDrawn) o.heldDirs.resize(g_heldDrawn);   // 창에 보인 묶음만
        HeldCard c[3]; HeldCards(o, c);
        int64_t unkDel = 0;
        for (int k : c[HK_UNK].dirs) { int64_t a = 0, b2 = 0; HeldLineCount(o, HK_UNK, k, a, b2); unkDel += a; }
        if (unkDel > 0) {   // 원인 모름을 지우는 것만 한 번 더 확인
            std::wstring m = Fmt(L"원인을 모르는 %lld개를 반대쪽에서도 지웁니다.\n휴지통이나 다른 자리에서 찾지 못한 파일들입니다.\n(PC는 휴지통, NAS는 #recycle 로 가서 나중에 되살릴 수 있습니다)\n\n지울까요?", unkDel);
            if (MessageBoxW(g_pop, m.c_str(), L"Mydrive · 확인", MB_OKCANCEL | MB_ICONWARNING | MB_DEFBUTTON2) != IDOK) return;
        }
        if (g_heldDemo) { AddAlert(A_CONFIRM, L"(화면 시험) 이대로 처리 — 아무것도 하지 않음"); return; }
        // 옮긴 것: 짝이 확인된 것을 먼저 풀어 둠 (원인 모름 묶음 안의 옮긴 것도) → 그 뒤 묶음별로 지우기/되살리기 (되살리기는 풀어 둔 것을 건드리지 않음)
        // ConfirmMoved 는 옮긴 것을 모두 풀어 버리므로, 옮긴 것을 하나도 되살리지 않을 때만
        bool allMoveDel = g_hcDel[HK_MOVE];
        for (int k : c[HK_MOVE].lineDir) if (!HeldLineDel(o, HK_MOVE, k)) allMoveDel = false;
        // 파일마다 고른 것 (줄 선택과 다른 것만): 엔진이 묶음 선택보다 먼저 처리
        std::map<int, std::vector<std::pair<std::string, bool>>> fc, fr;
        for (int i = 0; i < 3; i++)
            for (int k : c[i].lineDir) {
                auto& [ci, d] = o.heldDirs[k];
                bool base = HeldLineDel(o, i, k);
                auto f = g_fileDel.find(HeldLineKey(o, k) + L"#" + std::to_wstring(i));
                if (f != g_fileDel.end()) for (auto& [p, del] : f->second) if (del != base) (del ? fc : fr)[ci].push_back({p, d.lostOnPC});
            }
        // 원인 모름 묶음을 지우면서 그 안의 옮긴 것은 되살리기로 했으면: 옮긴 파일을 하나씩 되살림 (묶음 지우기가 같이 지우지 않게)
        if (!allMoveDel)
            for (int k : c[HK_UNK].dirs) {
                auto& [ci, d] = o.heldDirs[k];
                if (d.moved <= 0 || !HeldLineDel(o, HK_UNK, k) || HeldLineDel(o, HK_MOVE, k) || ci >= (int)g_engines.size()) continue;
                auto f = g_fileDel.find(HeldLineKey(o, k) + L"#" + std::to_wstring(HK_MOVE));
                for (auto& h : g_engines[ci]->HeldItems(d.rel, d.lostOnPC))
                    if (h.why == 'm' && !(f != g_fileDel.end() && f->second.count(h.p) && f->second.at(h.p))) fr[ci].push_back({h.p, d.lostOnPC});
            }
        for (auto& [ci, v] : fc) if (ci < (int)g_engines.size()) g_engines[ci]->ConfirmPaths(v);
        for (auto& [ci, v] : fr) if (ci < (int)g_engines.size()) g_engines[ci]->RestorePaths(v);
        if (allMoveDel && c[HK_MOVE].n > 0) for (auto& e : g_engines) if (e->HeldMoved(nullptr) > 0) e->ConfirmMoved();
        int64_t nd = 0, nr = 0;
        for (int i = 0; i < 3; i++)
            for (int k : c[i].dirs) {
                auto& [ci, d] = o.heldDirs[k];
                if (ci >= (int)g_engines.size()) continue;
                if (HeldLineDel(o, i, k)) { g_engines[ci]->ConfirmDir(d.rel, d.lostOnPC); nd += d.n; } else { g_engines[ci]->RestoreDir(d.rel, d.lostOnPC); nr += d.n; }
            }
        int64_t td = 0, trr = 0; HeldTotals(o, c, td, trr);
        AddAlert(A_CONFIRM, Fmt(L"대량 삭제 확인: 지움 %lld개 · 되살림 %lld개", td, trr));
        g_lineDel.clear(); g_fileDel.clear(); g_heldOpen.clear(); g_heldFiles.clear(); g_heldFilesN = 0;
    }
    else if (id == H_BATX) { for (auto& e : g_engines) e->BatchSeen(); }
    else if (id == H_BATLOG) { g_tab = 2; g_legend = false; }
    else if (id == H_BATBIN) ShellExecuteW(nullptr, L"open", L"shell:RecycleBinFolder", nullptr, nullptr, SW_SHOWNORMAL);
    else if (id == H_HALLDEL || id == H_HALLRES) {   // 카드 전체: 자리가 모자라 안 보이는 묶음까지 (전에는 보이는 묶음만 처리해 나머지가 남았음)
        bool del = id == H_HALLDEL;
        int64_t n = GetOverall().held;
        // 확인 없이 바로 (지운 것은 PC 휴지통·NAS #recycle 에 남음)
        g_batchReqAt = GetTickCount64(); g_batchReqN = (int)n; g_batchReqDel = del;
        if (!g_heldDemo) for (int ci = 0; ci < (int)g_engines.size(); ci++) {
            if (g_engines[ci]->stats.heldDeletes <= 0) continue;
            for (auto& d : g_engines[ci]->HeldDirs(nullptr)) {
                g_heldBusy[std::to_wstring(ci) + L"|" + W(d.rel) + (d.lostOnPC ? L"|pc" : L"|nas") + L"#-1"] = GetTickCount64();   // HeldLineKey 와 같은 꼴
                if (del) g_engines[ci]->ConfirmDir(d.rel, d.lostOnPC); else g_engines[ci]->RestoreDir(d.rel, d.lostOnPC);
            }
        }
        g_heldSubs.clear(); g_heldOpen.clear(); g_heldFiles.clear(); g_heldFilesN = 0;
        AddAlert(A_CONFIRM, Fmt(del ? L"전부 지움: %lld개" : L"전부 되살림: %lld개", n) + (g_heldDemo ? L" (화면 시험)" : L""));
    }
    else if (id >= H_HSUB && id < H_HSUB + 60) {   // 하위 폴더 하나: 그 안의 파일 전부
        int k = (id - H_HSUB) / 12, s = (id - H_HSUB) % 12 / 2; bool del = (id - H_HSUB) % 2 == 0;
        Overall o = GetOverall();
        if (k < (int)o.heldDirs.size()) {
            auto& sc = HeldSubsOf(o, k);
            if (s < (int)sc.v.size()) {
                auto sb = sc.v[s]; int ci = o.heldDirs[k].first;
                g_heldBusy[HeldLineKey(o, k) + L"/" + W(sb.rel)] = GetTickCount64();
                if (!g_heldDemo && ci < (int)g_engines.size()) { if (del) g_engines[ci]->ConfirmPaths(sb.items); else g_engines[ci]->RestorePaths(sb.items); }
                std::wstring sp = W(sb.rel); for (auto& ch : sp) if (ch == L'/') ch = L'\\';
                AddAlert(A_CONFIRM, Fmt(del ? L"%d개 지움: " : L"%d개 되살림: ", sb.n) + (k < (int)g_heldDirAbs.size() ? g_heldDirAbs[k] : L"") + (sp.empty() ? L"" : L"\\" + sp) + (g_heldDemo ? L" (화면 시험)" : L""));
                g_heldSubs.erase(HeldLineKey(o, k));
                if (g_heldOpen == HeldLineKey(o, k) + L"#-1") { g_heldOpen.clear(); g_heldFiles.clear(); g_heldFilesN = 0; }
            }
        }
    }
    else if (id >= H_HELDDIR && id < H_HELDDIR + 5 && id - H_HELDDIR < (int)g_heldDirAbs.size()) RevealInExplorer(g_heldDirAbs[id - H_HELDDIR]);
    else if ((id >= H_HELDDEL && id < H_HELDDEL + 5) || (id >= H_HELDRES && id < H_HELDRES + 5)) {
        bool del = id < H_HELDRES; int k = id - (del ? H_HELDDEL : H_HELDRES);
        if (k < (int)g_heldKey.size()) {
            auto& [ci, rel, onPC] = g_heldKey[k];
            if (ci < (int)g_engines.size()) {
                Overall o = GetOverall();
                if (k < (int)o.heldDirs.size()) { g_heldBusy[HeldLineKey(o, k) + L"#-1"] = GetTickCount64(); if (g_heldOpen == HeldLineKey(o, k) + L"#-1") g_heldOpen.clear(); }
                if (!g_heldDemo) { if (del) g_engines[ci]->ConfirmDir(rel, onPC); else g_engines[ci]->RestoreDir(rel, onPC); }
                AddAlert(A_CONFIRM, (del ? L"지우기: " : L"되살리기: ") + (k < (int)g_heldDirAbs.size() ? g_heldDirAbs[k] : W(rel)) + (g_heldDemo ? L" (화면 시험)" : L""));
            }
        }
    }
    else if (id >= H_CONN && id < H_CONN + 100 && id - H_CONN < (int)g_engines.size()) ShellExecuteW(g_pop, L"open", g_engines[id - H_CONN]->cfg().localRoot.c_str(), nullptr, nullptr, SW_SHOWNORMAL);
    else if (id >= H_STUCKCOPY && id < H_STUCKCOPY + 100 && id - H_STUCKCOPY < (int)g_stuckView.size()) CopyText(g_stuckView[id - H_STUCKCOPY].abs);
    else if (id >= H_STUCKOPEN && id < H_STUCKOPEN + 100 && id - H_STUCKOPEN < (int)g_stuckView.size()) RevealInExplorer(g_stuckView[id - H_STUCKOPEN].abs);
    else if (id >= H_STUCKFIND && id < H_STUCKFIND + 100) g_stuckViewAt = 0;
    else if (id >= H_KILL && id < H_KILL + 1000) KillHolder((id - H_KILL) / 10, (id - H_KILL) % 10);
    else if (id >= H_RECENTCOPY && id < H_SUMROW) { if (auto p = PathOfHit(id)) CopyText(*p); }
    InvalidateRect(g_pop, nullptr, FALSE);
}

static int HitIdAt(LPARAM lp) { auto* t = g_cv.HitAt(GET_X_LPARAM(lp) / g_cv.scale, GET_Y_LPARAM(lp) / g_cv.scale); return t ? t->id : 0; }
static LRESULT CALLBACK PopupProc(HWND h, UINT msg, WPARAM wp, LPARAM lp) {
    switch (msg) {
    case WM_CREATE: {
        g_pop = h;
        BOOL dark = TRUE; DwmSetWindowAttribute(h, 20 /*DWMWA_USE_IMMERSIVE_DARK_MODE*/, &dark, sizeof dark);
        int corner = 2 /*DWMWCP_ROUND*/; DwmSetWindowAttribute(h, 33 /*DWMWA_WINDOW_CORNER_PREFERENCE*/, &corner, sizeof corner);
        COLORREF border = RGB(58, 62, 72); DwmSetWindowAttribute(h, 34 /*DWMWA_BORDER_COLOR*/, &border, sizeof border);
        g_cv.Init(h);
        g_popTip = CreateWindowExW(WS_EX_TOPMOST, TOOLTIPS_CLASSW, nullptr, WS_POPUP | TTS_ALWAYSTIP | TTS_NOPREFIX, 0, 0, 0, 0, h, nullptr, g_inst, nullptr);
        TOOLINFOW ti{sizeof ti}; ti.uFlags = TTF_IDISHWND | TTF_SUBCLASS; ti.hwnd = h; ti.uId = (UINT_PTR)h; ti.lpszText = LPSTR_TEXTCALLBACKW;
        SendMessageW(g_popTip, TTM_ADDTOOLW, 0, (LPARAM)&ti);
        SendMessageW(g_popTip, TTM_SETMAXTIPWIDTH, 0, 420);
        SendMessageW(g_popTip, TTM_SETDELAYTIME, TTDT_AUTOPOP, 30000);
        return 0;
    }
    case WM_NOTIFY: {
        auto* nm = (NMHDR*)lp;
        if (nm->hwndFrom == g_popTip && nm->code == TTN_GETDISPINFOW) { ((NMTTDISPINFOW*)lp)->lpszText = (LPWSTR)g_hoverTip.c_str(); return 0; }
        return 0;
    }
    case WM_PAINT: { PAINTSTRUCT ps; BeginPaint(h, &ps); Render(); EndPaint(h, &ps); return 0; }
    case WM_ERASEBKGND: return 1;
    case WM_SIZE: g_cv.Resize(); InvalidateRect(h, nullptr, FALSE); return 0;
    case WM_DPICHANGED: { RECT* r = (RECT*)lp; SetWindowPos(h, nullptr, r->left, r->top, r->right - r->left, r->bottom - r->top, SWP_NOZORDER | SWP_NOACTIVATE); g_cv.Resize(); return 0; }
    case WM_ACTIVATE:
        if (LOWORD(wp) == WA_INACTIVE && !g_pinned && IsWindowVisible(h)) {
            // 우리 앱의 다른 창(설정·메시지 상자·메뉴)으로 넘어간 것이면 닫지 않음 — 고정 단추는 건드리지 않음
            HWND to = (HWND)lp; DWORD pid = 0;
            if (to) GetWindowThreadProcessId(to, &pid);
            if (!to || pid != GetCurrentProcessId()) Popup_Hide();
        }
        return 0;
    case WM_NCHITTEST: {
        LRESULT r = DefWindowProcW(h, msg, wp, lp);
        if (r != HTCLIENT) return r;
        POINT pt{GET_X_LPARAM(lp), GET_Y_LPARAM(lp)}; ScreenToClient(h, &pt);
        float x = pt.x / g_cv.scale, y = pt.y / g_cv.scale;
        if (g_rcHeader.in(x, y) && !g_cv.HitAt(x, y)) return HTCAPTION;   // 머리줄을 끌어 창 옮기기
        return HTCLIENT;
    }
    case WM_MOUSEMOVE: {
        float x = GET_X_LPARAM(lp) / g_cv.scale, y = GET_Y_LPARAM(lp) / g_cv.scale;
        auto* hit = g_cv.HitAt(x, y);
        int id = hit ? hit->id : 0;
        std::wstring tip = hit ? hit->tip : L"";
        if (id != g_cv.hover) {
            g_cv.hover = id;
            if (tip != g_hoverTip) { g_hoverTip = tip; SendMessageW(g_popTip, TTM_POP, 0, 0); }
            InvalidateRect(h, nullptr, FALSE);
        }
        TRACKMOUSEEVENT tme{sizeof tme, TME_LEAVE, h, 0}; TrackMouseEvent(&tme);
        return 0;
    }
    case WM_MOUSELEAVE: g_cv.hover = 0; g_hoverTip.clear(); InvalidateRect(h, nullptr, FALSE); return 0;
    case WM_SETCURSOR:
        if (LOWORD(lp) == HTCLIENT) {
            POINT pt; GetCursorPos(&pt); ScreenToClient(h, &pt);
            auto* hit = g_cv.HitAt(pt.x / g_cv.scale, pt.y / g_cv.scale);
            SetCursor(LoadCursorW(nullptr, hit && hit->hand && hit->id ? IDC_HAND : IDC_ARROW));
            return TRUE;
        }
        break;
    case WM_LBUTTONDOWN: g_cv.hover = HitIdAt(lp); g_cv.pressed = g_cv.hover; SetCapture(h); InvalidateRect(h, nullptr, FALSE); return 0;
    case WM_LBUTTONUP: {
        ReleaseCapture();
        int p = g_cv.pressed; g_cv.pressed = 0;
        if (p && p == HitIdAt(lp)) OnClick(p);
        InvalidateRect(h, nullptr, FALSE);
        return 0;
    }
    case WM_LBUTTONDBLCLK:
        g_cv.hover = HitIdAt(lp);
        if (auto p = PathOfHit(g_cv.hover)) RevealInExplorer(*p);
        return 0;
    case WM_RBUTTONUP:
        g_cv.hover = HitIdAt(lp);
        if (auto p = PathOfHit(g_cv.hover)) PathMenu(*p);
        else if (g_cv.hover >= H_CONN && g_cv.hover < H_CONN + 100 && g_cv.hover - H_CONN < (int)g_engines.size()) ConnMenu(g_cv.hover - H_CONN, true);
        else if (g_cv.hover >= H_CONNPAUSE && g_cv.hover < H_CONNPAUSE + 100) ConnMenu(g_cv.hover - H_CONNPAUSE, false);
        return 0;
    case WM_MOUSEWHEEL: {
        POINT pt{GET_X_LPARAM(lp), GET_Y_LPARAM(lp)}; ScreenToClient(h, &pt);
        float x = pt.x / g_cv.scale, y = pt.y / g_cv.scale, d = -GET_WHEEL_DELTA_WPARAM(wp) / 120.f * 66;
        if (g_tab == 0 && g_rcRecent.in(x, y)) g_scrollRecent += d;
        if (g_tab == 2 && g_rcLog.in(x, y)) g_scrollLog += d;
        InvalidateRect(h, nullptr, FALSE);
        return 0;
    }
    case WM_KEYDOWN: if (wp == VK_ESCAPE) Popup_Hide(); return 0;
    case WM_CLOSE: Popup_Hide(); return 0;
    }
    return DefWindowProcW(h, msg, wp, lp);
}
static void Popup_Create() {
    WNDCLASSEXW wc{sizeof wc};
    wc.style = CS_DBLCLKS | CS_DROPSHADOW; wc.lpfnWndProc = PopupProc; wc.hInstance = g_inst; wc.lpszClassName = L"MydrivePopup";
    wc.hCursor = LoadCursorW(nullptr, IDC_ARROW);
    wc.hIcon = LoadIconW(g_inst, MAKEINTRESOURCEW(1));
    RegisterClassExW(&wc);
    CreateWindowExW(WS_EX_TOOLWINDOW | WS_EX_TOPMOST, L"MydrivePopup", L"Mydrive", WS_POPUP, 0, 0, 490, 760, nullptr, nullptr, g_inst, nullptr);
}

// ---------- 트레이 메뉴 (SynoWatch 와 같은 구성) ----------
enum { IDM_OPEN = 300, IDM_COPYNOW, IDM_COPYSTUCK, IDM_SUM, IDM_LOG, IDM_P30, IDM_P60, IDM_P180, IDM_SYNC, IDM_SETTINGS, IDM_UPDATE, IDM_EXIT, IDM_RESCAN, IDM_WEB };
static std::wstring UpdateMenuLabel();   // update.inc: 새 판이 있으면 메뉴 글자, 없으면 빈 값
static void UpdateInstallNow();
static void TrayMenu() {
    // 묶음: 창 / 동기화 / 경로·보기 / 설정 / 종료 (메뉴 색은 app.cpp DarkMenus 로 어둡게)
    HMENU m = CreatePopupMenu();
    AppendMenuW(m, MF_STRING | MF_DEFAULT, IDM_OPEN, L"Mydrive 창 열기");
    AppendMenuW(m, MF_SEPARATOR, 0, nullptr);
    AppendMenuW(m, MF_STRING, IDM_SYNC, AnyPaused() ? L"지금 동기화 (멈춤 풀기)" : L"지금 동기화");
    AppendMenuW(m, MF_STRING | (g_rescanning ? MF_GRAYED : 0), IDM_RESCAN, g_rescanning ? L"NAS 다시 확인하는 중…" : L"NAS 다시 확인 (NAS에서 바꾼 것 바로 찾기)");
    HMENU p = CreatePopupMenu();
    AppendMenuW(p, MF_STRING, IDM_P30, L"30분"); AppendMenuW(p, MF_STRING, IDM_P60, L"1시간"); AppendMenuW(p, MF_STRING, IDM_P180, L"3시간");
    AppendMenuW(m, MF_POPUP, (UINT_PTR)p, L"잠시 멈춤");
    AppendMenuW(m, MF_SEPARATOR, 0, nullptr);
    AppendMenuW(m, MF_STRING, IDM_SUM, L"요약 보기");
    AppendMenuW(m, MF_STRING, IDM_LOG, L"기록 보기");
    AppendMenuW(m, MF_STRING, IDM_WEB, L"웹드라이브 연결·끊기");
    AppendMenuW(m, MF_STRING | (g_lastFile.empty() ? MF_GRAYED : 0), IDM_COPYNOW, L"지금 위치 경로 복사");
    AppendMenuW(m, MF_STRING, IDM_COPYSTUCK, L"막힌 경로 복사");
    AppendMenuW(m, MF_SEPARATOR, 0, nullptr);
    AppendMenuW(m, MF_STRING, IDM_SETTINGS, L"설정…");
    std::wstring upd = UpdateMenuLabel();
    if (!upd.empty()) AppendMenuW(m, MF_STRING, IDM_UPDATE, upd.c_str());
    AppendMenuW(m, MF_SEPARATOR, 0, nullptr);
    AppendMenuW(m, MF_STRING, IDM_EXIT, L"Mydrive 종료");
    POINT pt; GetCursorPos(&pt);
    SetForegroundWindow(g_main);
    TrackPopupMenu(m, TPM_RIGHTBUTTON | TPM_BOTTOMALIGN, pt.x, pt.y, 0, g_main, nullptr);
    PostMessageW(g_main, WM_NULL, 0, 0);
    DestroyMenu(m);
}
static void TrayCommand(int id) {
    switch (id) {
    case IDM_OPEN: Popup_Show(); break;
    case IDM_COPYNOW: if (!g_lastFile.empty()) CopyText(LocalPathOf(g_lastConn, g_lastFile)); break;
    case IDM_COPYSTUCK: {
        Overall o = GetOverall();
        if (o.stuck.empty()) TrayBalloon(L"Mydrive", L"지금 막힌 항목이 없습니다", NIIF_INFO);
        else CopyText(LocalPathOf(ConnName(o.stuck[0].first), W(o.stuck[0].second.p)));
        break;
    }
    case IDM_SUM: Popup_Show(1); break;
    case IDM_LOG: Popup_Show(2); break;
    case IDM_WEB: Popup_Show(3); break;
    case IDM_P30: PauseAll(30); break;
    case IDM_P60: PauseAll(60); break;
    case IDM_P180: PauseAll(180); break;
    case IDM_SYNC: SyncNow(); break;
    case IDM_RESCAN: RescanNow(); break;
    case IDM_SETTINGS: OpenSettings(); break;
    case IDM_UPDATE: UpdateInstallNow(); break;
    }
}
static void RefreshMain() { Popup_Invalidate(); }
