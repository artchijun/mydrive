// tools.inc — 탐색기 오른쪽 클릭 메뉴와 그 창 (이전 버전 / 지운 파일 되살리기 / NAS 경로 복사)
//   app.cpp 안에 포함됨. 메뉴를 누르면 Mydrive.exe --versions "경로" 처럼 새로 실행되어 이 창만 띄움.

// ---------- 오른쪽 클릭 메뉴 등록 (Mydrive 폴더 안에서만 보이게) ----------
// Windows 11 탐색기는 사용자별(HKCU) 메뉴 등록을 무시한다 (시험으로 확인: HKCU의 어느 자리에 넣어도 안 보임).
// 그래서 PC 전체(HKLM)에 넣고, 넣고 빼는 일만 관리자 승인을 받아 따로 실행한다:
//   Mydrive.exe --register-shell / --unregister-shell
// 어느 폴더에서 보일지는 경로 대신 'Mydrive가 관리하는 항목' 속성으로 고른다 → 연결이 바뀌어도 다시 등록할 필요 없음.
static const wchar_t* kVerbKeys[] = {L"Software\\Classes\\AllFilesystemObjects\\shell\\Mydrive", L"Software\\Classes\\Directory\\Background\\shell\\Mydrive"};
static HKEY g_verbHive = HKEY_LOCAL_MACHINE;
static void RegSz(const std::wstring& key, const wchar_t* name, const std::wstring& v) {
    RegSetKeyValueW(g_verbHive, key.c_str(), name, REG_SZ, v.c_str(), (DWORD)((v.size() + 1) * sizeof(wchar_t)));
}
static void RemoveOldUserVerbs() { for (auto k : kVerbKeys) RegDeleteTreeW(HKEY_CURRENT_USER, k); }   // 예전 판이 넣던 것

// ---------- 탐색기 왼쪽 목록 (Mydrive · 연결이름) ----------
// 탐색 연동을 켜면 Windows가 사용자 영역(HKCU)에 목록 항목을 만들지만, 이 Windows 11은 새로 생긴 HKCU 항목을 무시함
// (시험: HKCU만으로는 안 보이고, 같은 항목을 PC 전체(HKLM)에도 넣으니 보임). 그래서 관리자 승인 때 HKLM에 옮겨 적음.
static const wchar_t* kNsKey = L"Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\Desktop\\NameSpace";
static std::vector<std::wstring> MydriveNavIds() {   // Windows가 만든 Mydrive 연결 항목 (이름이 "Mydrive!" 로 시작)
    std::vector<std::wstring> v; HKEY k;
    if (RegOpenKeyExW(HKEY_CURRENT_USER, kNsKey, 0, KEY_READ, &k) != ERROR_SUCCESS) return v;
    wchar_t name[128];
    for (DWORD i = 0;; i++) {
        DWORD n = 128; if (RegEnumKeyExW(k, i, name, &n, nullptr, nullptr, nullptr, nullptr) != ERROR_SUCCESS) break;
        wchar_t def[512]; DWORD dn = sizeof def;
        if (RegGetValueW(k, name, nullptr, RRF_RT_REG_SZ, nullptr, def, &dn) == ERROR_SUCCESS && wcsncmp(def, L"Mydrive!", 8) == 0) v.push_back(name);
    }
    RegCloseKey(k);
    return v;
}
static std::vector<std::wstring> MirroredNavIds() {   // 우리가 HKLM에 옮겨 적은 것 (표시값 MydriveNav)
    std::vector<std::wstring> v; HKEY k;
    if (RegOpenKeyExW(HKEY_LOCAL_MACHINE, kNsKey, 0, KEY_READ, &k) != ERROR_SUCCESS) return v;
    wchar_t name[128];
    for (DWORD i = 0;; i++) {
        DWORD n = 128; if (RegEnumKeyExW(k, i, name, &n, nullptr, nullptr, nullptr, nullptr) != ERROR_SUCCESS) break;
        DWORD mark = 0, mn = sizeof mark;
        if (RegGetValueW(k, name, L"MydriveNav", RRF_RT_REG_DWORD, nullptr, &mark, &mn) == ERROR_SUCCESS && mark == 1) v.push_back(name);
    }
    RegCloseKey(k);
    return v;
}
static void RemoveNavMirror(const std::wstring& id) {
    RegDeleteTreeW(HKEY_LOCAL_MACHINE, (std::wstring(kNsKey) + L"\\" + id).c_str());
    RegDeleteTreeW(HKEY_LOCAL_MACHINE, (L"Software\\Classes\\CLSID\\" + id).c_str());
}
static bool MirrorNav() {   // 예전 판이 HKLM 에 만든 탐색 창 사본을 지움 (지금은 앱이 'Mydrive' 하나만 직접 만듦)
    for (auto& id : MirroredNavIds()) RemoveNavMirror(id);
    SHChangeNotify(SHCNE_ASSOCCHANGED, SHCNF_IDLIST, nullptr, nullptr);
    return true;
}
static bool NavMirrorsCurrent() {
    auto want = MydriveNavIds(), have = MirroredNavIds();
    std::sort(want.begin(), want.end()); std::sort(have.begin(), have.end());
    return want == have;
}

static bool RemoveShellVerbs() {
    bool ok = true;
    for (auto k : kVerbKeys) { LSTATUS s = RegDeleteTreeW(HKEY_LOCAL_MACHINE, k); if (s != ERROR_SUCCESS && s != ERROR_FILE_NOT_FOUND) ok = false; }
    for (auto& id : MirroredNavIds()) RemoveNavMirror(id);
    SHChangeNotify(SHCNE_ASSOCCHANGED, SHCNF_IDLIST, nullptr, nullptr);
    return ok;
}
// 메뉴 구성이 바뀌면 이 숫자를 올림 → 업데이트 설치 때 다시 등록 (관리자 승인 한 번)
static const DWORD kMenuVersion = 8;   // 8: 바로 보기   // 6: 다른 동기화 작업으로 옮기기, 7: 구분선·하위 메뉴 없앰 (어두운 모드에서 옛 모양으로 그려짐)   // 3: 항목마다 아이콘, 4: 항상 유지/공간 확보
// 지금 등록된 메뉴가 이 실행 파일·이 구성인지
static bool ShellVerbsCurrent() {
    wchar_t buf[1024]; DWORD n = sizeof buf, ver = 0, vn = sizeof ver;
    if (RegGetValueW(HKEY_LOCAL_MACHINE, kVerbKeys[0], L"MydriveMenuVersion", RRF_RT_REG_DWORD, nullptr, &ver, &vn) != ERROR_SUCCESS || ver != kMenuVersion) return false;
    std::wstring k = std::wstring(kVerbKeys[0]) + L"\\shell\\99open\\command";
    if (RegGetValueW(HKEY_LOCAL_MACHINE, k.c_str(), nullptr, RRF_RT_REG_SZ, nullptr, buf, &n) != ERROR_SUCCESS) return false;
    return _wcsicmp(buf, (L"\"" + ExePath() + L"\"").c_str()) == 0 && MirroredNavIds().empty();
}
static bool RegisterShellVerbs() {
    for (auto k : kVerbKeys) RegDeleteTreeW(HKEY_LOCAL_MACHINE, k);
    HKEY t;
    if (RegCreateKeyExW(HKEY_LOCAL_MACHINE, kVerbKeys[0], 0, nullptr, 0, KEY_SET_VALUE, nullptr, &t, nullptr) != ERROR_SUCCESS) return false;   // 관리자 아님
    RegCloseKey(t);
    std::wstring applies = L"System.StorageProviderId:=\"Mydrive\"";
    std::wstring exe = ExePath(), q = L"\"" + exe + L"\"";
    for (int bg = 0; bg < 2; bg++) {
        std::wstring k = kVerbKeys[bg];
        RegSz(k, L"MUIVerb", L"Mydrive");
        RegSz(k, L"Icon", exe + L",0");
        RegSz(k, L"SubCommands", L"");
        RegSz(k, L"AppliesTo", applies);
        if (bg == 0) { DWORD ver = kMenuVersion; RegSetKeyValueW(HKEY_LOCAL_MACHINE, k.c_str(), L"MydriveMenuVersion", REG_DWORD, &ver, sizeof ver); }
        std::wstring arg = bg ? L"\"%V\"" : L"\"%1\"";
        // 원드라이브처럼: 파일에 하는 일(유지·공간 확보·버전·경로) 먼저, 그다음 동기화 제어
        //   키 이름 순서대로 나옴. file: 파일·폴더를 눌렀을 때만 (빈 곳 메뉴에는 없음)
        //   구분선(CommandFlags 0x20)과 하위 메뉴는 쓰지 않음: Windows 11 어두운 모드에서 이 둘만 옛 모양(굵은 회색 줄·검은 화살표)으로 그려짐.
        //   잠시 멈춤·다시 시작은 트레이 메뉴에 있음.
        struct V { const wchar_t* id; const wchar_t* name; const wchar_t* sw; const wchar_t* icon; bool sep, file; };
        static const V top[] = {
            {L"00view", L"바로 보기 (받으며 열기)", L"--view", L"0", false, true},
            {L"01keep", L"항상 이 장치에 유지", L"--keep", L"-209", false, false},
            {L"02free", L"공간 확보", L"--free", L"-210", false, false},
            {L"11versions", L"버전 기록…", L"--versions", L"-206", false, true},
            {L"12deleted", L"지운 파일 되살리기…", L"--deleted", L"-207", false, false},
            {L"13copy", L"NAS 경로 복사", L"--copy-nas", L"-208", false, false},
            {L"14moveto", L"다른 동기화 작업으로 옮기기…", L"--move-to", L"-211", false, true},
            {L"21status", L"동기화 상태 보기…", L"--status", L"-205", false, false},
            {L"22syncnow", L"지금 동기화", L"--sync-now", L"-201", false, false},
            {L"23skip", L"이 폴더 동기화에서 제외 / 다시 포함", L"--toggle-skip", L"-204", false, true},
            {L"99open", L"Mydrive 열기", L"", L"0", false, false},
        };
        static const V sub[] = {
            {L"1now", L"지금 동기화", L"--sync-now", L"-201", false, false},
            {L"2p30", L"30분 일시 중지", L"--pause30", L"-202", true, false},
            {L"3p60", L"1시간 일시 중지", L"--pause60", L"-202", false, false},
            {L"4p180", L"3시간 일시 중지", L"--pause180", L"-202", false, false},
            {L"5resume", L"다시 시작", L"--resume", L"-203", false, false},
            {L"6skip", L"이 폴더 동기화에서 제외 / 다시 포함", L"--toggle-skip", L"-204", true, true},
        };
        auto put = [&](const std::wstring& base, const V& v, bool firstShown) {
            std::wstring vk = base + L"\\shell\\" + v.id;
            RegSz(vk, L"MUIVerb", v.name);
            if (*v.icon) RegSz(vk, L"Icon", exe + L"," + v.icon);   // Mydrive.exe 안의 아이콘
            if (v.sep && !firstShown) { DWORD f = 0x20; RegSetKeyValueW(HKEY_LOCAL_MACHINE, vk.c_str(), L"CommandFlags", REG_DWORD, &f, sizeof f); }   // ECF_SEPARATORBEFORE
            if (v.sw) RegSz(vk + L"\\command", nullptr, *v.sw ? q + L" " + v.sw + L" " + arg : q);
            return vk;
        };
        bool first = true;
        for (auto& v : top) {
            if (bg && v.file) continue;
            V vv = v;
            std::wstring vk = put(k, vv, first); first = false;
            if (!v.sw) {   // '동기화' 하위 메뉴
                RegSz(vk, L"SubCommands", L"");
                bool f2 = true;
                for (auto& c : sub) { if (bg && c.file) continue; put(vk, c, f2); f2 = false; }
            }
        }
    }
    MirrorNav();   // 탐색기 왼쪽 목록도 함께
    SHChangeNotify(SHCNE_ASSOCCHANGED, SHCNF_IDLIST, nullptr, nullptr);
    return true;
}
// 관리자 승인 창을 띄워 --register-shell / --unregister-shell 을 실행하고 끝날 때까지 기다림
static bool RunElevated(const wchar_t* arg) {
    std::wstring exe = ExePath();
    SHELLEXECUTEINFOW se{sizeof se};
    se.fMask = SEE_MASK_NOCLOSEPROCESS; se.lpVerb = L"runas"; se.lpFile = exe.c_str(); se.lpParameters = arg; se.nShow = SW_HIDE;
    if (!ShellExecuteExW(&se) || !se.hProcess) return false;   // 승인 거절
    WaitForSingleObject(se.hProcess, 30000);
    DWORD code = 1; GetExitCodeProcess(se.hProcess, &code); CloseHandle(se.hProcess);
    return code == 0;
}

// ---------- 경로 → 연결 ----------
struct ConnPath { int conn = -1; std::string rel; };
static ConnPath FindConn(std::wstring path) {
    if (path.compare(0, 4, L"\\\\?\\") == 0) path = path.substr(4);
    while (path.size() > 3 && path.back() == L'\\') path.pop_back();
    for (int i = 0; i < (int)g_cfg.conns.size(); i++) {
        std::wstring root = g_cfg.conns[i].local; while (root.size() > 3 && root.back() == L'\\') root.pop_back();
        if (root.empty() || path.size() < root.size() || _wcsnicmp(path.c_str(), root.c_str(), root.size()) != 0) continue;
        if (path.size() == root.size()) return {i, ""};
        if (path[root.size()] != L'\\') continue;
        std::wstring r = path.substr(root.size() + 1);
        for (auto& ch : r) if (ch == L'\\') ch = L'/';
        return {i, U(r)};
    }
    return {};
}
// ---------- 바로 보기 ----------
// 동기화 폴더의 파일 → 웹드라이브(NAS 전체를 붙인 드라이브)에서 같은 파일 경로. 크기가 같은 것만 (다른 파일을 열지 않게)
static std::wstring WebPathOf(const ConnPath& cp, uint64_t size, bool mountedOnly) {
    if (cp.conn < 0) return L"";
    std::wstring rel = W(cp.rel); for (auto& ch : rel) if (ch == L'/') ch = L'\\';
    std::wstring leaf = g_cfg.conns[cp.conn].local; while (!leaf.empty() && leaf.back() == L'\\') leaf.pop_back();
    leaf = leaf.substr(leaf.find_last_of(L'\\') + 1);
    for (auto& w : g_cfg.conns) {
        if (!w.web || w.mount.size() < 2 || w.name.rfind("~rc:", 0) == 0 || w.name.rfind("~phone:", 0) == 0) continue;
        if (mountedOnly && w.off) continue;
        for (const std::wstring& top : {W(g_cfg.conns[cp.conn].name), leaf}) {
            std::wstring cand = w.mount.substr(0, 2) + L"\\" + top + L"\\" + rel;
            WIN32_FILE_ATTRIBUTE_DATA a{};
            if (GetFileAttributesExW(cand.c_str(), GetFileExInfoStandard, &a) && !(a.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) &&
                ((((uint64_t)a.nFileSizeHigh << 32) | a.nFileSizeLow) == size)) return cand;
        }
    }
    return L"";
}
static void ViewNow(const ConnPath& cp, const std::wstring& path) {
    WIN32_FILE_ATTRIBUTE_DATA a{};
    if (!GetFileAttributesExW(path.c_str(), GetFileExInfoStandard, &a) || (a.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY)) return;
    uint64_t size = ((uint64_t)a.nFileSizeHigh << 32) | a.nFileSizeLow;
    bool online = (a.dwFileAttributes & 0x00400000 /*RECALL_ON_DATA_ACCESS*/) != 0;
    if (!online) { ShellExecuteW(nullptr, nullptr, path.c_str(), nullptr, nullptr, SW_SHOWNORMAL); return; }   // 이미 이 PC 에 있음: 그냥 열기
    // 뒤에서 이 PC 로 받아 둠 (나눠 받기). 다음부터는 PC 에서 바로 열림
    std::wstring hp = path;
    std::thread([hp] {   // 앱이 막 켜져 아직 연결 중이면 실패하므로 몇 번 다시 해 봄
        std::wstring lp = hp.compare(0, 4, L"\\\\?\\") == 0 ? hp : L"\\\\?\\" + hp;
        for (int k = 0; k < 6 && !cloud::Hydrate(lp); k++) Sleep(5000);
    }).detach();
    std::wstring web = WebPathOf(cp, size, true);
    if (!web.empty()) { ShellExecuteW(nullptr, nullptr, web.c_str(), nullptr, nullptr, SW_SHOWNORMAL); return; }
    // 붙어 있는 웹드라이브에 없음: 꺼 둔 NAS 웹드라이브를 켜고(켠 채로 둠) 뒤에서 붙기를 기다렸다가 엶 — 화면은 멈추지 않음
    bool any = false;
    for (int i = 0; i < (int)g_cfg.conns.size(); i++) {
        Conn& w = g_cfg.conns[i];
        if (!w.web || !w.off || w.mount.size() < 2 || w.name.rfind("~rc:", 0) == 0 || w.name.rfind("~phone:", 0) == 0) continue;
        WebToggle(i); any = true;
    }
    ConnPath c2 = cp; std::wstring p2 = path;
    std::thread([c2, p2, size, any] {
        std::wstring w;
        for (int k = 0; any && k < 80 && w.empty(); k++) { Sleep(250); w = WebPathOf(c2, size, true); }
        if (!w.empty()) { ShellExecuteW(nullptr, nullptr, w.c_str(), nullptr, nullptr, SW_SHOWNORMAL); return; }
        TrayBalloon(L"바로 보기", L"이 파일이 있는 NAS 웹드라이브를 찾지 못해, 다 받은 뒤에 엽니다.\n(웹드라이브 탭에서 NAS 폴더를 추가하면 바로 볼 수 있음)", NIIF_INFO);
        ShellExecuteW(nullptr, nullptr, p2.c_str(), nullptr, nullptr, SW_SHOWNORMAL);
    }).detach();
}
static std::wstring NsText(int64_t ns) {
    if (ns <= 0) return L"";
    FILETIME ft = NsToFt(ns), lt; FileTimeToLocalFileTime(&ft, &lt);
    SYSTEMTIME st; FileTimeToSystemTime(&lt, &st);
    return Fmt(L"%04d-%02d-%02d %02d:%02d", st.wYear, st.wMonth, st.wDay, st.wHour, st.wMinute);
}
// 지금부터 얼마 전인지: 방금 / N분 전 / N시간 전 / N일 전 / N개월 전 / N년 전
static std::wstring AgoText(int64_t ns) {
    if (ns <= 0) return L"";
    FILETIME now; GetSystemTimeAsFileTime(&now);
    FILETIME ft = NsToFt(ns);
    int64_t d = ((((int64_t)now.dwHighDateTime << 32) | now.dwLowDateTime) - (((int64_t)ft.dwHighDateTime << 32) | ft.dwLowDateTime)) / 10000000;   // 초
    if (d < 60) return L"방금";
    if (d < 3600) return Fmt(L"%d분 전", (int)(d / 60));
    if (d < 86400) return Fmt(L"%d시간 전", (int)(d / 3600));
    if (d < 86400 * 30) return Fmt(L"%d일 전", (int)(d / 86400));
    if (d < 86400 * 365) return Fmt(L"%d개월 전", (int)(d / (86400 * 30)));
    return Fmt(L"%d년 전", (int)(d / (86400 * 365)));
}
// 날짜 · 얼마 전 (예: 2026-12-07 17:48 · 4시간 전)
static std::wstring WhenText(int64_t ns) { return ns <= 0 ? L"" : NsText(ns) + L" · " + AgoText(ns); }
static std::wstring SizeW(int64_t b) {
    const wchar_t* u[] = {L"B", L"KB", L"MB", L"GB", L"TB"}; double v = (double)b; int i = 0;
    while (v >= 1024 && i < 4) { v /= 1024; i++; }
    return i == 0 ? Fmt(L"%.0f B", v) : Fmt(v < 10 ? L"%.1f %s" : L"%.0f %s", v, u[i]);
}

// ---------- NAS 경로 복사 ----------
static int CopyNasPath(const std::wstring& path) {
    ConnPath cp = FindConn(path);
    if (cp.conn < 0) { MessageBoxW(nullptr, L"Mydrive로 맞추는 폴더 안의 파일이 아닙니다.", L"Mydrive", MB_ICONINFORMATION); return 1; }
    auto& c = g_cfg.conns[cp.conn];
    // 서버가 알려 주는 NAS 공유 폴더 경로가 있으면 \\NAS\공유\... 로, 없으면 "연결이름/경로"
    std::wstring out;
    Http http(ActiveServer(), g_cfg.token);
    Resp r = http.Req(L"GET", "/v1/roots", {}, nullptr, 10);
    json j = r.ok() ? json::parse(r.body, nullptr, false) : json();
    if (j.is_array()) for (auto& e : j) if (e.value("name", std::string()) == c.name) {
        std::string share = e.value("share", std::string());   // 예: /DESKTOP/작업
        if (!share.empty()) {
            URL_COMPONENTS uc{sizeof uc}; wchar_t host[256] = {}; uc.lpszHostName = host; uc.dwHostNameLength = 256;
            WinHttpCrackUrl(ActiveServer().c_str(), 0, 0, &uc);
            out = L"\\\\" + std::wstring(host) + W(share);
            if (!cp.rel.empty()) out += L"/" + W(cp.rel);
            for (auto& ch : out) if (ch == L'/') ch = L'\\';
        }
    }
    if (out.empty()) out = L"NAS " + W(c.name) + (cp.rel.empty() ? L"" : L"/" + W(cp.rel));
    // 클립보드에는 주인 창이 있어야 함 (없으면 넣기가 실패)
    if (!g_main) g_main = CreateWindowExW(0, L"STATIC", L"", 0, 0, 0, 0, 0, HWND_MESSAGE, nullptr, g_inst, nullptr);
    CopyText(out);
    return 0;
}

// ---------- 오른쪽 클릭의 동기화 명령 (떠 있는 Mydrive 안에서 실행) ----------
static std::shared_ptr<Engine> EngineOf(int conn) {
    if (conn < 0 || conn >= (int)g_cfg.conns.size()) return nullptr;
    for (auto& e : g_engines) if (e->cfg().name == g_cfg.conns[conn].name) return e;
    return nullptr;
}
static std::wstring ShowRel(int conn, const std::string& rel) {
    return W(g_cfg.conns[conn].name) + (rel.empty() ? L"" : L" / " + W(rel));
}

// 상태 창: 계산이 잠깐 걸릴 수 있어 따로 스레드에서 (Mydrive 창이 멈추지 않게)
static void StatusDialog(std::shared_ptr<Engine> e, std::wstring where, std::string rel, std::wstring abs) {
    ItemStatus s = e->Status(rel);
    bool paused = e->Paused(), online = e->stats.online.load();
    int waitN = s.upWait + s.downWait + s.delWait + s.both + s.checkWait;
    std::wstring head;
    if (!s.found) head = L"아직 Mydrive 목록에 없습니다";
    else if (s.excluded) head = L"동기화에서 제외한 항목입니다";
    else if (s.failing || s.locked) head = L"막힌 파일이 있습니다";
    else if (waitN || s.transferring) head = paused ? L"일시 중지 — 맞출 것이 남아 있습니다" : L"맞추는 중입니다";
    else if (!online) head = L"NAS에 연결되어 있지 않습니다";
    else head = paused ? L"일시 중지 중" : L"NAS와 모두 맞춰져 있습니다";
    std::wstring c = L"위치: " + abs + L"\n";
    if (!s.found) c += L"\n방금 만든 항목이면 몇 초 뒤 반영됩니다. 제외 규칙(설정의 '제외할 이름')에 걸린 이름일 수도 있습니다.\n";
    else if (s.excluded) c += L"\nPC와 NAS의 내용은 그대로 두고, 서로 맞추지 않습니다.\n다시 맞추려면 오른쪽 클릭 → Mydrive → '동기화에서 제외 / 다시 포함'.\n";
    else {
        if (s.dir) c += Fmt(L"파일 %d개 · 폴더 %d개 · %s\n", s.files, s.dirs > 0 ? s.dirs - (rel.empty() ? 0 : 1) : 0, SizeW(s.bytes).c_str());
        c += Fmt(L"\nNAS와 맞춰진 파일: %d개\n", s.synced);
        if (s.upWait) c += Fmt(L"PC → NAS 올릴 것: %d개\n", s.upWait);
        if (s.downWait) c += Fmt(L"NAS → PC 받을 것: %d개\n", s.downWait);
        if (s.delWait) c += Fmt(L"지운 것을 반대쪽에도 지울 것: %d개\n", s.delWait);
        if (s.both) c += Fmt(L"양쪽에서 바뀌어 둘 다 남길 것: %d개\n", s.both);
        if (s.checkWait) c += Fmt(L"내용 비교할 것: %d개\n", s.checkWait);
        if (s.transferring) c += Fmt(L"지금 옮기는 중: %d개\n", s.transferring);
        if (s.locked) c += Fmt(L"다른 프로그램이 쓰는 중이라 기다림: %d개\n", s.locked);
        if (s.failing) c += Fmt(L"옮기기 실패(다시 시도 중): %d개\n", s.failing);
        if (s.excludedN) c += Fmt(L"제외된 항목: %d개\n", s.excludedN);
        if (s.files) c += Fmt(L"\nPC에 받아 둔 용량: %s · 온라인 전용(내용은 NAS에만): %d개\n", SizeW(s.localBytes).c_str(), s.onlineOnly);
    }
    c += std::wstring(L"\n연결: ") + (online ? L"NAS에 연결됨" : L"연결 안 됨 (다시 연결을 시도하는 중)");
    if (paused) c += L" · 일시 중지 (" + ClockAfter(e->PausedLeftMs()) + L"까지)\n멈춘 동안 PC나 NAS에서 바뀐 것은 아직 이 숫자에 들어 있지 않습니다. 다시 시작하면 확인해 맞춥니다.";
    std::wstring more;
    for (auto& [p, why] : s.issues) more += W(p) + L"\n    " + W(why) + L"\n";
    TASKDIALOG_BUTTON btns[] = {{100, L"지금 동기화"}};
    TASKDIALOGCONFIG tc{sizeof tc};
    tc.dwFlags = TDF_ALLOW_DIALOG_CANCELLATION | TDF_SIZE_TO_CONTENT;
    tc.dwCommonButtons = TDCBF_CLOSE_BUTTON;
    tc.pszWindowTitle = L"Mydrive — 동기화 상태";
    tc.hMainIcon = LoadIconW(g_inst, MAKEINTRESOURCEW(1)); tc.dwFlags |= TDF_USE_HICON_MAIN;
    tc.pszMainInstruction = head.c_str();
    tc.pszContent = c.c_str();
    if (!more.empty()) { tc.pszExpandedInformation = more.c_str(); tc.pszExpandedControlText = L"맞추지 못한 항목 접기"; tc.pszCollapsedControlText = L"맞추지 못한 항목 보기"; }
    if (s.found && !s.excluded) { tc.pButtons = btns; tc.cButtons = 1; }
    tc.nDefaultButton = IDCLOSE;
    int btn = 0;
    TaskDialogIndirect(&tc, &btn, nullptr, nullptr);
    if (btn == 100) { if (e->Paused()) e->Pause(0); e->RunNow(); }
}

// ---------- 다른 동기화 작업으로 옮기기 ----------
//   탐색기로 옮기면 Windows 가 온라인 전용 파일을 먼저 다 받은 뒤 옮김(동기화 폴더 밖으로 나가는 자리표시 규칙) → 큰 폴더는 오래 걸림.
//   이 메뉴는 NAS 에서 먼저 옮기고(/v1/move toRoot, 공유 폴더가 달라도 reflink 라 순간),
//   PC 에서는 원래 자리의 것을 휴지통으로 보내고 새 자리에는 자리표시만 만듦 → 받기·올리기가 없음.
//   여러 개를 고르면 탐색기가 하나씩 부르므로 0.7초 모았다가 한 번에 물음.
static std::vector<std::wstring> g_moveBatch;
#define MOVE_TIMER 77
static std::wstring PickFolder(HWND owner, const std::wstring& start, const wchar_t* title) {
    std::wstring out;
    IFileOpenDialog* d = nullptr;
    if (FAILED(CoCreateInstance(CLSID_FileOpenDialog, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&d)))) return out;
    DWORD o; d->GetOptions(&o); d->SetOptions(o | FOS_PICKFOLDERS | FOS_FORCEFILESYSTEM);
    d->SetTitle(title); d->SetOkButtonLabel(L"여기로 옮기기");
    IShellItem* si = nullptr;
    if (!start.empty() && SUCCEEDED(SHCreateItemFromParsingName(start.c_str(), nullptr, IID_PPV_ARGS(&si)))) { d->SetFolder(si); si->Release(); }
    if (SUCCEEDED(d->Show(owner))) {
        IShellItem* it = nullptr;
        if (SUCCEEDED(d->GetResult(&it))) { PWSTR p = nullptr; if (SUCCEEDED(it->GetDisplayName(SIGDN_FILESYSPATH, &p))) { out = p; CoTaskMemFree(p); } it->Release(); }
    }
    d->Release();
    return out;
}
static void MoveToBatch() {
    std::vector<std::wstring> items; items.swap(g_moveBatch);
    if (items.empty()) return;
    ConnPath a = FindConn(items[0]);
    if (a.conn < 0 || g_cfg.conns[a.conn].web) { TrayBalloon(L"다른 동기화 작업으로 옮기기", L"Mydrive로 맞추는 폴더 안의 항목만 옮길 수 있습니다.", NIIF_WARNING); return; }
    std::vector<std::string> rels;
    for (auto& p : items) { ConnPath c = FindConn(p); if (c.conn == a.conn && !c.rel.empty()) rels.push_back(c.rel); }
    if (rels.empty()) { TrayBalloon(L"다른 동기화 작업으로 옮기기", L"연결 폴더 전체는 옮길 수 없습니다. 그 안의 파일·폴더를 고르세요.", NIIF_WARNING); return; }
    std::wstring start;
    for (int i = 0; i < (int)g_cfg.conns.size(); i++) if (i != a.conn && !g_cfg.conns[i].web && !g_cfg.conns[i].local.empty()) { start = g_cfg.conns[i].local; break; }
    if (start.empty()) { TrayBalloon(L"다른 동기화 작업으로 옮기기", L"옮겨 갈 다른 동기화 작업이 없습니다.", NIIF_WARNING); return; }
    std::wstring title = Fmt(L"%d개를 옮길 곳 고르기 — 다른 동기화 작업 폴더 안 (NAS 안에서 바로 옮김)", (int)rels.size());
    SetForegroundWindow(g_main);
    wchar_t testDest[MAX_PATH] = {};   // 시험용: 고르기 창 대신 이 폴더로 (MYDRIVE_MOVETO_TEST)
    std::wstring dest = GetEnvironmentVariableW(L"MYDRIVE_MOVETO_TEST", testDest, MAX_PATH) ? std::wstring(testDest) : PickFolder(nullptr, start, title.c_str());
    if (dest.empty()) return;
    ConnPath b = FindConn(dest);
    if (b.conn < 0 || g_cfg.conns[b.conn].web) { TrayBalloon(L"다른 동기화 작업으로 옮기기", L"고른 곳이 Mydrive로 맞추는 폴더가 아닙니다:\n" + dest, NIIF_WARNING); return; }
    if (b.conn == a.conn) { TrayBalloon(L"다른 동기화 작업으로 옮기기", L"같은 작업 안에서는 탐색기로 옮기세요 (이름만 바뀌어 바로 끝납니다).", NIIF_INFO); return; }
    auto ea = EngineOf(a.conn), eb = EngineOf(b.conn);
    if (!ea) { TrayBalloon(L"다른 동기화 작업으로 옮기기", L"원래 작업이 지금 꺼져 있습니다.", NIIF_WARNING); return; }
    std::string ra = g_cfg.conns[a.conn].name, rb = g_cfg.conns[b.conn].name, base = b.rel;
    std::wstring server = ActiveServer(); std::string token = g_cfg.token;
    std::thread([=] {
        Http http(server, token);
        int ok = 0; std::wstring fails;
        for (auto& rel : rels) {
            std::string to = base.empty() ? Leaf(rel) : base + "/" + Leaf(rel);
            ItemStatus st = ea->Status(rel);
            if (st.upWait || st.both || st.transferring || st.failing || st.locked || st.checkWait) { fails += W(Leaf(rel)) + L" — 아직 NAS에 올리지 않은 변경이 있음\n"; continue; }
            Resp r = http.Req(L"POST", "/v1/move", {{"root", ra}, {"from", rel}, {"to", to}, {"toRoot", rb}}, nullptr, 900);
            if (!r.ok()) {
                fails += W(Leaf(rel)) + (r.status == 409 ? L" — 옮길 자리에 같은 이름이 있음" : L" — " + W(r.error.empty() ? std::to_string(r.status) : r.error)) + L"\n";
                continue;
            }
            ea->ForgetMoved(rel);
            ok++;
            std::lock_guard<std::mutex> g(g_evMu);
            SYSTEMTIME tm; GetLocalTime(&tm);
            wchar_t ts[32]; swprintf(ts, 32, L"%04d-%02d-%02d %02d:%02d:%02d", tm.wYear, tm.wMonth, tm.wDay, tm.wHour, tm.wMinute, tm.wSecond);
            g_evPending.push_back(EvRow{ts, W(rb), L"⇄ 작업 사이 옮김", W(to), L"← " + W(ra) + L": " + W(rel) + L" · 메뉴로 · NAS 안에서 바로"});
            if (!g_evPosted) g_evPosted = PostMessageW(g_main, WM_APP_EVENT, 0, 0) != FALSE;
        }
        if (eb) eb->Kick();
        std::wstring msg = Fmt(L"%d개를 %s 로 옮겼습니다. PC에는 자리표시로 생깁니다.", ok, W(rb).c_str());
        if (!fails.empty()) msg += L"\n옮기지 못함:\n" + fails;
        TrayBalloon(L"다른 동기화 작업으로 옮기기", msg, fails.empty() ? NIIF_INFO : NIIF_WARNING);
    }).detach();
}

static void ShellCmd(const std::wstring& cmd, const std::wstring& path) {
    if (cmd == L"settings") { OpenSettings(); return; }   // Mydrive.exe --settings x : 설정 창 (시험·바로 가기용)
    if (cmd == L"move-to") { g_moveBatch.push_back(path); SetTimer(g_main, MOVE_TIMER, 700, nullptr); return; }
    // Mydrive.exe --add-cloud drive:H  (구글 드라이브를 H: 로) — 웹드라이브 탭의 [Google Drive]/[OneDrive] 와 같음
    if (cmd == L"add-cloud") {
        size_t c = path.find(L':');
        std::wstring t = c == std::wstring::npos ? path : path.substr(0, c), l = c == std::wstring::npos ? L"" : path.substr(c + 1);
        if ((t == L"drive" || t == L"onedrive") && l.size() == 1 && iswalpha(l[0]) && g_cloudBusy.empty()) CloudLogin(U(t), (wchar_t)towupper(l[0]));
        return;
    }
    ConnPath cp = FindConn(path);
    if (cmd == L"pause30" || cmd == L"pause60" || cmd == L"pause180") {
        int m = cmd == L"pause30" ? 30 : cmd == L"pause60" ? 60 : 180;
        PauseAll(m);
        TrayBalloon(L"동기화 일시 중지", MinText(m) + L" 동안 멈춥니다 (" + ClockAfter((uint64_t)m * 60000) + L"까지). 다시 시작하려면 오른쪽 클릭 → Mydrive → '동기화 다시 시작'.", NIIF_INFO);
        return;
    }
    if (cmd == L"resume") {
        bool was = AnyPaused();
        PauseAll(0);
        for (auto& e : g_engines) e->Kick();
        TrayBalloon(L"동기화 다시 시작", was ? L"동기화를 다시 시작했습니다." : L"멈춰 있지 않았습니다. 지금 한 번 맞춰 봅니다.", NIIF_INFO);
        return;
    }
    if (cp.conn < 0) { TrayBalloon(L"Mydrive", L"Mydrive로 맞추는 폴더 밖의 항목입니다:\n" + path, NIIF_WARNING); return; }
    auto e = EngineOf(cp.conn);
    if (cmd == L"sync-now") {
        if (!e) return;
        bool was = AnyPaused();
        if (was) PauseAll(0);
        e->RunNow();
        TrayBalloon(L"지금 동기화", ShowRel(cp.conn, cp.rel) + L"\n" + (was ? L"일시 중지를 풀고 NAS와 맞춥니다." : L"NAS와 바로 맞춥니다."), NIIF_INFO);
        return;
    }
    if (cmd == L"view") {   // 바로 보기: 아직 안 받은 파일을 웹드라이브 쪽에서 바로 열고(필요한 조각만), 뒤에서 이 PC 로 받아 둠
        ViewNow(cp, path);
        return;
    }
    if (cmd == L"test-split" || cmd == L"test-split-cut") {   // 시험용: NAS 파일을 나눠 받기로 %TEMP%\mydrive-split-test.bin 에 받음 (-cut: 40% 에서 끊음)
        if (e) { bool cut = cmd == L"test-split-cut"; std::string rel = cp.rel; std::thread([e, rel, cut] { e->TestSplit(rel, cut); }).detach(); }
        return;
    }
    if (cmd == L"keep" || cmd == L"free") {   // 여러 개를 고르면 하나씩 불림 → 실패할 때만 알림
        bool keep = cmd == L"keep";
        { size_t s = path.find_last_of(L"\\/"); std::wstring leaf = s == std::wstring::npos ? path : path.substr(s + 1);
          if (!keep && SkipLocalName(leaf)) { TrayBalloon(L"공간 확보", leaf + L"\n동기화에서 뺀 파일이라 NAS에 없습니다. 비우면 내용이 사라지므로 하지 않았습니다.", NIIF_WARNING); return; } }
        if (!cloud::SetKeep(path, keep))
            TrayBalloon(keep ? L"항상 이 장치에 유지" : L"공간 확보", ShowRel(cp.conn, cp.rel) + L"\n바꾸지 못했습니다 (파일이 열려 있거나 아직 맞추는 중).", NIIF_WARNING);
        if (e) e->PinAsked(path, keep);   // 사용자가 직접 시킨 일: '정한 때에' 연결이라도 때를 기다리지 않고 바로 받기·비우기 (Kick 만으로는 21시 같은 다음 때까지 기다렸음)
        return;
    }
    if (cmd == L"toggle-skip") {
        auto& c = g_cfg.conns[cp.conn];
        if (cp.rel.empty()) { TrayBalloon(L"동기화에서 제외", L"연결 폴더 전체는 여기서 뺄 수 없습니다. 설정에서 연결을 끄거나 지우세요.", NIIF_WARNING); return; }
        auto it = std::find(c.skip.begin(), c.skip.end(), cp.rel);
        if (it != c.skip.end()) {
            c.skip.erase(it);
            SaveCfg(); StartEngines();
            TrayBalloon(L"동기화에 다시 포함", W(cp.rel) + L"\n다시 NAS와 맞춥니다.", NIIF_INFO);
            return;
        }
        for (auto& s : c.skip)
            if (cp.rel.size() > s.size() && cp.rel.compare(0, s.size(), s) == 0 && cp.rel[s.size()] == '/') {
                TrayBalloon(L"동기화에서 제외", L"위 폴더 '" + W(s) + L"'가 이미 제외되어 있습니다. 그 폴더에서 '다시 포함'을 고르세요.", NIIF_INFO);
                return;
            }
        // 이 안에 따로 제외해 둔 것은 하나로 합침
        c.skip.erase(std::remove_if(c.skip.begin(), c.skip.end(), [&](const std::string& s) {
            return s.size() > cp.rel.size() && s.compare(0, cp.rel.size(), cp.rel) == 0 && s[cp.rel.size()] == '/'; }), c.skip.end());
        c.skip.push_back(cp.rel);
        SaveCfg(); StartEngines();
        TrayBalloon(L"동기화에서 제외", W(cp.rel) + L"\nPC와 NAS의 내용은 그대로 두고, 이제 서로 맞추지 않습니다.", NIIF_INFO);
        return;
    }
    if (cmd == L"status") {
        if (!e) { TrayBalloon(L"Mydrive", L"이 연결은 지금 꺼져 있습니다.", NIIF_WARNING); return; }
        std::wstring where = ShowRel(cp.conn, cp.rel);
        std::thread(StatusDialog, e, where, cp.rel, path).detach();
        return;
    }
}

// ---------- 이전 버전 / 지운 파일 창 ----------
enum { IDT_LIST = 800, IDT_OPEN, IDT_RESTORE, IDT_SAVE, IDT_CLOSE, IDT_INFO, IDT_PATH };
#define WM_APP_TLOADED (WM_APP + 20)
#define WM_APP_TDONE (WM_APP + 21)
struct ToolItem { std::string p, id; int64_t replaced = 0, s = 0, m = 0; int n = 0; };
static struct {
    bool deleted = false;          // false: 한 파일의 이전 버전 / true: 폴더의 지운 파일
    int conn = -1; std::string rel; std::wstring abs;
    HWND win = nullptr, list = nullptr, info = nullptr;
    std::vector<ToolItem> items;
    bool busy = false;
} T;

static void ToolLoad() {
    T.busy = true;
    SetWindowTextW(T.info, L"NAS에서 목록을 가져오는 중…");
    HWND h = T.win; std::wstring server = ActiveServer(); std::string token = g_cfg.token, root = g_cfg.conns[T.conn].name, rel = T.rel; bool del = T.deleted;
    std::thread([=] {
        Http http(server, token);
        Resp r = del ? http.Req(L"GET", "/v1/deleted", {{"root", root}}, nullptr, 120) : http.Req(L"GET", "/v1/versions", {{"root", root}, {"path", rel}}, nullptr, 60);
        auto* s = new std::string(r.ok() ? r.body : "\x01" + (r.error.empty() ? std::to_string(r.status) + " " + r.body : r.error));
        if (!PostMessageW(h, WM_APP_TLOADED, 0, (LPARAM)s)) delete s;
    }).detach();
}
static void ToolFill(const std::string& body) {
    T.items.clear();
    ListView_DeleteAllItems(T.list);
    json j = json::parse(body, nullptr, false);
    if (j.is_array()) for (auto& e : j) {
        ToolItem it;
        if (T.deleted) {
            it.p = e.value("p", std::string());
            if (!T.rel.empty() && !(it.p.size() > T.rel.size() && it.p.compare(0, T.rel.size(), T.rel) == 0 && it.p[T.rel.size()] == '/')) continue;   // 이 폴더 안만
            auto& v = e["v"]; it.id = v.value("id", std::string()); it.replaced = v.value("replaced", (int64_t)0); it.s = v.value("s", (int64_t)0); it.m = v.value("m", (int64_t)0);
            it.n = e.value("n", 0);
        } else {
            it.p = T.rel; it.id = e.value("id", std::string()); it.replaced = e.value("replaced", (int64_t)0); it.s = e.value("s", (int64_t)0); it.m = e.value("m", (int64_t)0);
        }
        T.items.push_back(it);
    }
    for (int i = 0; i < (int)T.items.size(); i++) {
        auto& it = T.items[i];
        std::wstring c0 = T.deleted ? W(it.p.substr(T.rel.empty() ? 0 : T.rel.size() + 1)) : WhenText(it.m);   // 이전 버전: 저장한 시각이 먼저
        LVITEMW li{}; li.mask = LVIF_TEXT; li.iItem = i; li.pszText = (LPWSTR)c0.c_str();
        ListView_InsertItem(T.list, &li);
        std::wstring c1 = T.deleted ? WhenText(it.replaced) : SizeW(it.s), c2 = T.deleted ? SizeW(it.s) : WhenText(it.replaced);
        ListView_SetItemText(T.list, i, 1, (LPWSTR)c1.c_str());
        ListView_SetItemText(T.list, i, 2, (LPWSTR)c2.c_str());
        if (T.deleted) { std::wstring c3 = Fmt(L"%d개", it.n); ListView_SetItemText(T.list, i, 3, (LPWSTR)c3.c_str()); }
    }
    if (!T.items.empty()) ListView_SetItemState(T.list, 0, LVIS_SELECTED | LVIS_FOCUSED, LVIS_SELECTED | LVIS_FOCUSED);
    SetWindowTextW(T.info, T.items.empty()
        ? (T.deleted ? L"이 폴더에는 되살릴 수 있는 지운 파일이 없습니다." : L"이 파일은 아직 이전 버전이 없습니다. 고치거나 덮어쓰면 그 전 판이 NAS에 남습니다.")
        : (T.deleted ? Fmt(L"지운 파일 %d개 · 고른 파일을 [되살리기]하면 원래 자리에 다시 생깁니다.", (int)T.items.size()).c_str()
                     : Fmt(L"이전 버전 %d개 · 가장 최근 것이 위에 있습니다.", (int)T.items.size()).c_str()));
    T.busy = false;
}
static std::vector<int> ToolSel() {
    std::vector<int> v;
    for (int i = -1; (i = ListView_GetNextItem(T.list, i, LVNI_SELECTED)) >= 0;) v.push_back(i);
    return v;
}
// ---------- 한 판 받기: 진행 표시 · 취소 · 이미 받은 사본 다시 쓰기 ----------
static struct {
    std::shared_ptr<Http> http;                      // 받는 중일 때만 (취소에 씀)
    std::shared_ptr<std::atomic<int64_t>> got;
    int64_t total = 0; DWORD t0 = 0; bool open = false;
} TD;
static void ToolBusyText() {
    if (!TD.http) return;
    int64_t n = *TD.got; double sec = (GetTickCount() - TD.t0) / 1000.0;
    std::wstring t = (TD.open ? L"그 판을 받는 중 " : L"저장하는 중 ") + SizeW(n) + L" / " + SizeW(TD.total);
    if (TD.total > 0) t += Fmt(L" (%d%%)", (int)(n * 100 / TD.total));
    if (sec > 1 && n > 0) {
        double bps = n / sec; t += L" · " + SizeW((int64_t)bps) + L"/초";
        if (TD.total > n) { int left = (int)((TD.total - n) / bps); t += left >= 60 ? Fmt(L" · 약 %d분 남음", left / 60 + 1) : Fmt(L" · 약 %d초 남음", left + 1); }
    }
    t += L"\n멈추려면 [받기 취소]를 누르세요.";
    SetWindowTextW(T.info, t.c_str());
}
static void ToolSetBusy(bool on) {
    T.busy = on;
    SetDlgItemTextW(T.win, IDT_CLOSE, on && TD.http ? L"받기 취소" : L"닫기");
    EnableWindow(GetDlgItem(T.win, IDT_OPEN), !on);
    EnableWindow(GetDlgItem(T.win, IDT_SAVE), !on);
    EnableWindow(GetDlgItem(T.win, IDT_RESTORE), !on);
    if (on && TD.http) SetTimer(T.win, 1, 500, nullptr); else KillTimer(T.win, 1);
}
static bool SameSize(const std::wstring& f, int64_t s) {
    WIN32_FILE_ATTRIBUTE_DATA a{};
    if (s <= 0 || !GetFileAttributesExW(f.c_str(), GetFileExInfoStandard, &a)) return false;
    return (((int64_t)a.nFileSizeHigh << 32) | a.nFileSizeLow) == s;
}
// 한 판을 받아 파일로 (먼저 .받는중 이름으로 받고, 다 받으면 제 이름으로 · 숨김 속성 없이)
// open: 다 받은 뒤 그 파일을 엽니다 (여는 일은 완료를 알린 뒤 따로 — 프로그램이 늦게 떠도 창이 멈추지 않게)
static void ToolFetch(const ToolItem& it, const std::wstring& out, bool open) {
    if (open && SameSize(out, it.s)) {                    // 아까 받은 사본이 그대로 있으면 다시 받지 않음
        SetWindowTextW(T.info, (L"아까 받은 사본을 엽니다: " + out).c_str());
        std::thread([out] { CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED); ShellExecuteW(nullptr, L"open", out.c_str(), nullptr, nullptr, SW_SHOWNORMAL); CoUninitialize(); }).detach();
        return;
    }
    TD.http = std::make_shared<Http>(ActiveServer(), g_cfg.token);
    TD.got = std::make_shared<std::atomic<int64_t>>(0);
    TD.total = it.s; TD.t0 = GetTickCount(); TD.open = open;
    ToolSetBusy(true); ToolBusyText();
    HWND h = T.win; auto http = TD.http; auto got = TD.got; std::string root = g_cfg.conns[T.conn].name;
    std::thread([=] {
        std::wstring part = out + L".받는중";
        Resp r = http->Download("/v1/version", {{"root", root}, {"path", it.p}, {"id", it.id}}, part, got.get());
        bool ok = r.ok();
        std::string err = ok ? "" : (r.error.empty() ? std::to_string(r.status) : r.error);
        if (ok) {
            SetFileAttributesW(part.c_str(), FILE_ATTRIBUTE_NORMAL);
            if (it.m) { HANDLE f = CreateFileW(part.c_str(), FILE_WRITE_ATTRIBUTES, 0, nullptr, OPEN_EXISTING, 0, nullptr); if (f != INVALID_HANDLE_VALUE) { FILETIME ft = NsToFt(it.m); SetFileTime(f, nullptr, nullptr, &ft); CloseHandle(f); } }
            if (!MoveFileExW(part.c_str(), out.c_str(), MOVEFILE_REPLACE_EXISTING)) {
                ok = false; err = GetLastError() == ERROR_SHARING_VIOLATION || GetLastError() == ERROR_ACCESS_DENIED ? "같은 이름의 파일이 열려 있어 바꿀 수 없음 (그 파일을 닫고 다시)" : "파일 이름을 바꾸지 못함";
                DeleteFileW(part.c_str());
            }
        } else DeleteFileW(part.c_str());
        std::wstring msg = ok ? (open ? L"받았습니다. 여는 중… (읽기용 사본: " + out + L")" : L"저장했습니다: " + out)
                              : (err == "취소됨" ? std::wstring(L"받기를 취소했습니다.") : (open ? L"받지 못했습니다: " : L"저장하지 못했습니다: ") + W(err));
        auto* s = new std::wstring(msg);
        if (!PostMessageW(h, WM_APP_TDONE, 0, (LPARAM)s)) delete s;
        if (ok && open) { CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED); ShellExecuteW(nullptr, L"open", out.c_str(), nullptr, nullptr, SW_SHOWNORMAL); CoUninitialize(); }
    }).detach();
}
static std::wstring VersionName(const ToolItem& it) {
    std::wstring leaf = W(Leaf(it.p)); size_t dot = leaf.rfind(L'.');
    std::wstring t = NsText(it.replaced); for (auto& ch : t) if (ch == L':') ch = L'.';
    std::wstring tag = L" (" + t + L" 판)";
    return dot == std::wstring::npos || dot == 0 ? leaf + tag : leaf.substr(0, dot) + tag + leaf.substr(dot);
}
static bool ToolReady(std::vector<int>& sel) {
    sel = ToolSel();
    if (T.busy) { if (!TD.http) SetWindowTextW(T.info, L"아직 하던 일을 마치는 중입니다. 잠시 뒤 다시 누르세요."); return false; }
    if (sel.empty()) { SetWindowTextW(T.info, L"먼저 목록에서 판을 하나 고르세요."); return false; }
    return true;
}
static void ToolOpen() {
    std::vector<int> sel; if (!ToolReady(sel)) return;
    ToolItem it = T.items[sel[0]];
    std::wstring dir = KnownFolder(FOLDERID_LocalAppData) + L"\\Temp\\Mydrive 이전 버전";
    SHCreateDirectoryExW(nullptr, dir.c_str(), nullptr);
    ToolFetch(it, dir + L"\\" + VersionName(it), true);
}
static void ToolSaveAs() {
    std::vector<int> sel; if (!ToolReady(sel)) return;
    ToolItem it = T.items[sel[0]];
    wchar_t file[MAX_PATH]; wcsncpy_s(file, VersionName(it).c_str(), _TRUNCATE);
    OPENFILENAMEW of{sizeof of}; of.hwndOwner = T.win; of.lpstrFile = file; of.nMaxFile = MAX_PATH;
    of.lpstrFilter = L"모든 파일\0*.*\0"; of.Flags = OFN_OVERWRITEPROMPT | OFN_PATHMUSTEXIST;
    SetWindowTextW(T.info, L"저장할 곳을 고르는 창을 열었습니다. (안 보이면 작업 표시줄에서 찾아 주세요)");
    AllowSetForegroundWindow(ASFW_ANY);   // 파일 고르기 창을 다른 프로그램이 대신 띄울 때도 앞에 나오게
    if (!GetSaveFileNameW(&of)) { SetWindowTextW(T.info, L"저장을 취소했습니다."); return; }
    ToolFetch(it, file, false);
}
static void ToolRestore() {
    std::vector<int> sel; if (!ToolReady(sel)) return;
    std::wstring q = T.deleted
        ? Fmt(L"고른 파일 %d개를 원래 자리에 되살릴까요?\n\nNAS에 다시 만들고, 곧 이 PC에도 나타납니다.", (int)sel.size())
        : L"이 파일을 고른 판(" + NsText(T.items[sel[0]].replaced) + L" 전)으로 되돌릴까요?\n\n지금 판은 지우지 않고 이전 버전으로 남겨 두므로, 다시 되돌릴 수 있습니다.";
    if (MessageBoxW(T.win, q.c_str(), L"Mydrive", MB_OKCANCEL | MB_ICONQUESTION) != IDOK) return;
    std::vector<ToolItem> its; for (int i : sel) its.push_back(T.items[i]);
    ToolSetBusy(true); SetWindowTextW(T.info, L"NAS에서 되돌리는 중…");
    HWND h = T.win; std::string root = g_cfg.conns[T.conn].name; bool del = T.deleted;
    std::thread([=] {
        Http http(ActiveServer(), g_cfg.token);
        int ok = 0; std::string err;
        for (auto& it : its) {
            Resp r = http.Req(L"POST", "/v1/restore", {{"root", root}, {"path", it.p}, {"id", it.id}}, nullptr, 300);
            if (r.ok()) ok++; else err = r.error.empty() ? std::to_string(r.status) + " " + r.body : r.error;
        }
        std::wstring msg = ok == (int)its.size()
            ? (del ? Fmt(L"%d개를 되살렸습니다. 곧 이 PC에도 나타납니다.", ok) : std::wstring(L"되돌렸습니다. 곧 이 PC의 파일도 그 판으로 바뀝니다."))
            : Fmt(L"%d개 중 %d개만 되살렸습니다: ", (int)its.size(), ok) + W(err);
        auto* s = new std::wstring(msg);
        if (!PostMessageW(h, WM_APP_TDONE, 1, (LPARAM)s)) delete s;
    }).detach();
}

static LRESULT CALLBACK ToolProc(HWND h, UINT msg, WPARAM wp, LPARAM lp) {
    LRESULT dr;
    if (DarkMsg(h, msg, wp, lp, dr)) return dr;
    switch (msg) {
    case WM_CREATE: {
        T.win = h;
        std::wstring name = T.rel.empty() ? g_cfg.conns[T.conn].local : W(Leaf(T.rel));
        HWND l1 = Ctl(h, L"STATIC", ((T.deleted ? L"지운 파일 되살리기 — " : L"이전 버전 — ") + name).c_str(), SS_LEFT | SS_NOPREFIX | SS_ENDELLIPSIS, 0);
        SendMessageW(l1, WM_SETFONT, (WPARAM)g_fontBig, TRUE);
        MoveWindow(l1, S(16), S(12), S(600), S(26), TRUE);
        HWND l2 = Ctl(h, L"STATIC", T.abs.c_str(), SS_LEFT | SS_NOPREFIX | SS_PATHELLIPSIS, IDT_PATH);
        SendMessageW(l2, WM_SETFONT, (WPARAM)g_fontSmall, TRUE);
        MoveWindow(l2, S(16), S(40), S(600), S(18), TRUE);
        T.list = Ctl(h, WC_LISTVIEWW, L"", LVS_REPORT | LVS_SHOWSELALWAYS | WS_TABSTOP | (T.deleted ? 0 : LVS_SINGLESEL), IDT_LIST, WS_EX_CLIENTEDGE);
        ListView_SetExtendedListViewStyle(T.list, LVS_EX_FULLROWSELECT | LVS_EX_DOUBLEBUFFER);
        if (T.deleted) { AddCol(T.list, 0, L"파일", 240); AddCol(T.list, 1, L"지운 시각", 200); AddCol(T.list, 2, L"크기", 75); AddCol(T.list, 3, L"남은 판", 65); }
        else { AddCol(T.list, 0, L"저장한 시각 (이 판이 생긴 때)", 245); AddCol(T.list, 1, L"크기", 80); AddCol(T.list, 2, L"덮어쓴 시각 (이 판이 밀려난 때)", 245); }
        MoveWindow(T.list, S(16), S(66), S(600), S(330), TRUE);
        T.info = Ctl(h, L"STATIC", L"", SS_LEFT | SS_NOPREFIX, IDT_INFO);
        SendMessageW(T.info, WM_SETFONT, (WPARAM)g_fontSmall, TRUE);
        MoveWindow(T.info, S(16), S(402), S(600), S(34), TRUE);
        struct B { int id; const wchar_t* t; const wchar_t* tip; } bs[] = {
            {IDT_OPEN, L"열어 보기", L"그 판을 임시 폴더에 받아 엽니다 (지금 파일은 그대로)"},
            {IDT_SAVE, L"다른 이름으로 저장…", L"그 판을 원하는 곳에 따로 저장합니다"},
            {IDT_RESTORE, L"이 판으로 되돌리기", L"NAS의 파일을 그 판으로 바꿉니다. 지금 판은 이전 버전으로 남습니다"},
            {IDT_CLOSE, L"닫기", L""},
        };
        HWND tip = MakeTip(h);
        int x = S(16);
        for (auto& b : bs) {
            if (T.deleted && (b.id == IDT_OPEN || b.id == IDT_SAVE)) continue;
            const wchar_t* t = (T.deleted && b.id == IDT_RESTORE) ? L"되살리기" : b.t;
            int w = b.id == IDT_SAVE ? S(150) : b.id == IDT_RESTORE ? S(150) : S(100);
            if (b.id == IDT_CLOSE) x = S(616) - w;
            HWND bt = Ctl(h, L"BUTTON", t, (b.id == IDT_RESTORE ? BS_DEFPUSHBUTTON : BS_PUSHBUTTON) | WS_TABSTOP, b.id);
            MoveWindow(bt, x, S(442), w, S(30), TRUE);
            if (*b.tip) AddTip(tip, bt, (T.deleted && b.id == IDT_RESTORE) ? L"고른 파일을 원래 자리에 다시 만듭니다 (가장 최근 판으로)" : b.tip);
            x += w + S(8);
        }
        DarkWindow(h); DarkenChildren(h);
        ToolLoad();
        return 0;
    }
    case WM_APP_TLOADED: {
        auto* s = (std::string*)lp;
        if (!s->empty() && (*s)[0] == '\x01') { SetWindowTextW(T.info, (L"목록을 가져오지 못했습니다: " + W(s->substr(1))).c_str()); T.busy = false; }
        else ToolFill(*s);
        delete s;
        return 0;
    }
    case WM_APP_TDONE: {
        auto* s = (std::wstring*)lp;
        TD.http.reset(); ToolSetBusy(false);
        if (wp == 1) ToolLoad();   // 되돌린 뒤 목록 새로
        SetWindowTextW(T.info, s->c_str());
        delete s;
        return 0;
    }
    case WM_CTLCOLORSTATIC: {
        HDC dc = (HDC)wp; SetBkColor(dc, kBg);
        SetTextColor(dc, ((HWND)lp == T.info || GetDlgCtrlID((HWND)lp) == IDT_PATH) ? kMuted : kText);
        return (LRESULT)g_brDark;
    }
    case WM_NOTIFY: {
        auto* nm = (NMHDR*)lp;
        if (nm->hwndFrom == T.list && nm->code == NM_DBLCLK) { if (T.deleted) ToolRestore(); else ToolOpen(); }
        return 0;
    }
    case WM_COMMAND:
        switch (LOWORD(wp)) {
        case IDT_OPEN: ToolOpen(); break;
        case IDT_SAVE: ToolSaveAs(); break;
        case IDT_RESTORE: case IDOK: ToolRestore(); break;
        case IDT_CLOSE: case IDCANCEL:
            if (TD.http) { TD.http->cancel = true; SetWindowTextW(T.info, L"취소하는 중…"); break; }   // 받는 중이면 받기만 멈춤
            DestroyWindow(h); break;
        }
        return 0;
    case WM_TIMER: if (wp == 1) ToolBusyText(); return 0;
    case WM_CLOSE:
        if (TD.http && MessageBoxW(h, L"아직 받는 중입니다. 멈추고 창을 닫을까요?", L"Mydrive", MB_OKCANCEL | MB_ICONQUESTION) != IDOK) return 0;
        if (TD.http) TD.http->cancel = true;
        DestroyWindow(h); return 0;
    case WM_DESTROY: PostQuitMessage(0); return 0;
    }
    return DefWindowProcW(h, msg, wp, lp);
}

// Mydrive.exe --versions/--deleted "경로" : 이 창만 띄우고 닫으면 끝
static int RunTool(bool deleted, std::wstring path) {
    if (path.compare(0, 4, L"\\\\?\\") == 0) path = path.substr(4);
    DWORD a = GetFileAttributesW(path.c_str());
    bool isDir = a != INVALID_FILE_ATTRIBUTES && (a & FILE_ATTRIBUTE_DIRECTORY);
    if (!deleted && isDir) deleted = true;                     // 폴더의 '이전 버전' = 그 폴더에서 지운 파일
    if (deleted && !isDir) path = path.substr(0, path.find_last_of(L'\\'));   // 파일에서 고르면 그 파일이 있는 폴더
    ConnPath cp = FindConn(path);
    if (cp.conn < 0) { MessageBoxW(nullptr, L"Mydrive로 맞추는 폴더 안이 아닙니다.", L"Mydrive", MB_ICONINFORMATION); return 1; }
    T.deleted = deleted; T.conn = cp.conn; T.rel = cp.rel; T.abs = path;
    WNDCLASSEXW wc{sizeof wc};
    wc.lpfnWndProc = ToolProc; wc.hInstance = g_inst; wc.lpszClassName = L"MydriveTool";
    wc.hCursor = LoadCursorW(nullptr, IDC_ARROW); wc.hbrBackground = g_brDark;
    wc.hIcon = LoadIconW(g_inst, MAKEINTRESOURCEW(1));
    RegisterClassExW(&wc);
    RECT rc{0, 0, S(632), S(486)};
    AdjustWindowRectEx(&rc, WS_OVERLAPPED | WS_CAPTION | WS_SYSMENU | WS_MINIMIZEBOX, FALSE, 0);
    POINT pt; GetCursorPos(&pt);
    HMONITOR mon = MonitorFromPoint(pt, MONITOR_DEFAULTTONEAREST); MONITORINFO mi{sizeof mi}; GetMonitorInfoW(mon, &mi);
    int w = rc.right - rc.left, hh = rc.bottom - rc.top;
    int x = mi.rcWork.left + (mi.rcWork.right - mi.rcWork.left - w) / 2, y = mi.rcWork.top + (mi.rcWork.bottom - mi.rcWork.top - hh) / 2;
    HWND h = CreateWindowExW(0, L"MydriveTool", deleted ? L"Mydrive — 지운 파일 되살리기" : L"Mydrive — 이전 버전",
                             WS_OVERLAPPED | WS_CAPTION | WS_SYSMENU | WS_MINIMIZEBOX, x, y, w, hh, nullptr, nullptr, g_inst, nullptr);
    ShowWindow(h, SW_SHOW); SetForegroundWindow(h);
    MSG m;
    while (GetMessageW(&m, nullptr, 0, 0) > 0) {
        if (IsDialogMessageW(h, &m)) continue;
        TranslateMessage(&m); DispatchMessageW(&m);
    }
    return 0;
}
