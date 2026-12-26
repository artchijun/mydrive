// webdrive.cpp — 웹드라이브 (설명은 webdrive.h)
//   WinFsp - Windows File System Proxy, Copyright (C) Bill Zissimopoulos — https://github.com/winfsp/winfsp
//   winfsp-x64.dll 은 늦게 불러옴(/DELAYLOAD): WinFsp 가 없는 PC 에서도 앱은 그대로 뜨고, 웹드라이브만 '설치 필요'로 알림
#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#define PNTSTATUS NTSTATUS*   // 이 SDK 의 winternl.h 에는 없음
#include <winfsp/winfsp.h>
#include "webdrive.h"
#include "util.h"
#include "http.h"
#include "../third_party/json.hpp"
#include <sddl.h>
#include <shlobj.h>
#include <shellapi.h>
#include <shared_mutex>
#include <unordered_map>
#include <map>
#include <set>
#include <vector>
#include <thread>
#include <memory>
#include <mutex>
#include <condition_variable>
#include <algorithm>
#pragma comment(lib, "advapi32.lib")
#pragma comment(lib, "delayimp.lib")

using json = nlohmann::json;

namespace md {

namespace {
struct Ent { bool d = false; int64_t s = 0, m = 0; uint64_t i = 0; };
struct Node { Ent e; std::set<std::string> kids; uint64_t loadedAt = 0; };   // loadedAt: 웹 폴더(나중에 읽기)에서 이 폴더 목록을 받은 때 (0 = 아직)

std::string Rel(PCWSTR fn) {   // L"\\가\\나.txt" → "가/나.txt"
    std::wstring w = fn ? fn : L"";
    while (!w.empty() && w[0] == L'\\') w.erase(0, 1);
    while (!w.empty() && w.back() == L'\\') w.pop_back();
    for (auto& c : w) if (c == L'\\') c = L'/';
    return U(w);
}
std::string Join(const std::string& dir, const std::string& name) { return dir.empty() ? name : dir + "/" + name; }
bool Under(const std::string& p, const std::string& dir) { return p.size() > dir.size() && p.compare(0, dir.size(), dir) == 0 && p[dir.size()] == '/'; }
UINT64 Ft(int64_t ns) { return (UINT64)(ns / 100 + EPOCH_DIFF_100NS); }
int64_t NowNs() { FILETIME ft; GetSystemTimeAsFileTime(&ft); return FtToNs(ft); }
int64_t FtNs(UINT64 ft) { FILETIME f{(DWORD)(ft & 0xffffffff), (DWORD)(ft >> 32)}; return FtToNs(f); }
bool EqNoCase(const std::string& a, const std::string& b) {
    std::wstring x = W(a), y = W(b);
    return CompareStringOrdinal(x.c_str(), (int)x.size(), y.c_str(), (int)y.size(), TRUE) == CSTR_EQUAL;
}
// 탐색기에 보이지 않을 이름: Windows 에서 쓸 수 없는 이름, 시놀로지 내부 폴더, 우리 임시 파일
bool Hidden(const std::string& p) {
    if (BadWinName(p)) return true;
    for (size_t i = 0; i < p.size();) {
        size_t j = p.find('/', i); if (j == std::string::npos) j = p.size();
        if (AlwaysSkipName(W(p.substr(i, j - i)))) return true;
        i = j + 1;
    }
    return false;
}
Ent FromJ(const json& j) {
    Ent e; if (!j.is_object()) return e; e.d = j.value("d", false); e.s = j.value("s", (int64_t)0); e.m = j.value("m", (int64_t)0); e.i = j.value("i", (uint64_t)0); return e;
}
bool g_loaded = false, g_loadOk = false;
std::mutex g_loadMu;
bool LoadWinFsp() {
    std::lock_guard<std::mutex> g(g_loadMu);
    // 못 불렀으면 다음에 다시 시도 (앱을 켜 둔 채 WinFsp 를 설치해도 바로 알아챔)
    static ULONGLONG last = 0;   // 화면을 그릴 때마다 부르므로 5초에 한 번만
    if (!g_loadOk && (!g_loaded || GetTickCount64() - last > 5000)) { g_loaded = true; last = GetTickCount64(); g_loadOk = NT_SUCCESS(FspLoad(nullptr)); }
    return g_loadOk;
}
}   // namespace

bool WinFspInstalled() { return LoadWinFsp(); }

std::wstring FreeDriveLetters() {
    DWORD used = GetLogicalDrives();
    std::wstring s;
    for (wchar_t c = L'D'; c <= L'Z'; c++) if (!(used & (1u << (c - L'A')))) s += c;
    return s;
}

// ---------- rclone ----------
std::wstring RcloneDir() {
    PWSTR p = nullptr; std::wstring s;
    if (SUCCEEDED(SHGetKnownFolderPath(FOLDERID_LocalAppData, 0, nullptr, &p))) s = p;
    CoTaskMemFree(p);
    s += L"\\Mydrive\\rclone";
    SHCreateDirectoryExW(nullptr, s.c_str(), nullptr);
    return s;
}
static std::wstring FindRclone(const std::wstring& dir) {
    if (GetFileAttributesW((dir + L"\\rclone.exe").c_str()) != INVALID_FILE_ATTRIBUTES) return dir + L"\\rclone.exe";
    WIN32_FIND_DATAW fd; HANDLE h = FindFirstFileW((dir + L"\\rclone-v*").c_str(), &fd);
    std::wstring best;
    if (h != INVALID_HANDLE_VALUE) {
        do if (fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) {
            std::wstring e = dir + L"\\" + fd.cFileName + L"\\rclone.exe";
            if (GetFileAttributesW(e.c_str()) != INVALID_FILE_ATTRIBUTES && e > best) best = e;   // 판 번호가 큰 것
        } while (FindNextFileW(h, &fd));
        FindClose(h);
    }
    return best;
}
// 창 없이 실행. wait: 끝날 때까지 기다리고 나간 코드를 돌려줌 (-1 = 실행 못 함). out: 화면 출력을 이 파일로
static DWORD RunHidden(std::wstring cmd, bool wait, const std::wstring& out = L"", HANDLE* proc = nullptr, DWORD waitMs = INFINITE) {
    STARTUPINFOW si{sizeof si}; PROCESS_INFORMATION pi{};
    HANDLE f = INVALID_HANDLE_VALUE;
    if (!out.empty()) {
        SECURITY_ATTRIBUTES sa{sizeof sa, nullptr, TRUE};
        f = CreateFileW(out.c_str(), GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE, &sa, CREATE_ALWAYS, 0, nullptr);
        if (f != INVALID_HANDLE_VALUE) { si.dwFlags = STARTF_USESTDHANDLES; si.hStdOutput = si.hStdError = f; si.hStdInput = GetStdHandle(STD_INPUT_HANDLE); }
    }
    BOOL ok = CreateProcessW(nullptr, cmd.data(), nullptr, nullptr, f != INVALID_HANDLE_VALUE, CREATE_NO_WINDOW, nullptr, RcloneDir().c_str(), &si, &pi);
    if (f != INVALID_HANDLE_VALUE) CloseHandle(f);
    if (!ok) return (DWORD)-1;
    CloseHandle(pi.hThread);
    DWORD code = 0;
    if (wait) { WaitForSingleObject(pi.hProcess, waitMs); if (!GetExitCodeProcess(pi.hProcess, &code)) code = (DWORD)-1; if (code == STILL_ACTIVE) { TerminateProcess(pi.hProcess, 1); code = (DWORD)-2; } }
    if (proc) *proc = pi.hProcess; else CloseHandle(pi.hProcess);
    return code;
}
static std::string ReadTail(const std::wstring& f, size_t n = 600) {
    HANDLE h = CreateFileW(f.c_str(), GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE, nullptr, OPEN_EXISTING, 0, nullptr);
    if (h == INVALID_HANDLE_VALUE) return "";
    LARGE_INTEGER sz{}; GetFileSizeEx(h, &sz);
    int64_t off = std::max<int64_t>(0, sz.QuadPart - (int64_t)n);
    SetFilePointerEx(h, LARGE_INTEGER{{(DWORD)(off & 0xffffffff), (LONG)(off >> 32)}}, nullptr, FILE_BEGIN);
    std::string b((size_t)(sz.QuadPart - off), '\0'); DWORD got = 0;
    ReadFile(h, b.data(), (DWORD)b.size(), &got, nullptr); CloseHandle(h);
    b.resize(got);
    return b;
}
static std::mutex g_rcMu;   // 받기·설정을 한 번에 하나만
std::wstring RcloneExe(bool download, std::string* err) {
    std::lock_guard<std::mutex> g(g_rcMu);
    std::wstring dir = RcloneDir(), e = FindRclone(dir);
    if (!e.empty() || !download) { if (e.empty() && err) *err = "rclone 이 아직 없음"; return e; }
    // 공식 사이트에서 받아 풂 (Windows 에 들어 있는 tar 로)
    std::wstring zip = dir + L"\\rclone-current.zip";
    Http h(L"https://downloads.rclone.org", ""); h.plain = true;
    Resp r = h.Download("/rclone-current-windows-amd64.zip", {}, zip);
    if (!r.ok()) { if (err) *err = "rclone 을 받지 못함 (" + (r.error.empty() ? std::to_string(r.status) : r.error) + ")"; return L""; }
    SetFileAttributesW(zip.c_str(), FILE_ATTRIBUTE_NORMAL);
    wchar_t sys[MAX_PATH]; GetSystemDirectoryW(sys, MAX_PATH);
    DWORD rc = RunHidden(L"\"" + std::wstring(sys) + L"\\tar.exe\" -xf \"" + zip + L"\" -C \"" + dir + L"\"", true, L"", nullptr, 120000);
    DeleteFileW(zip.c_str());
    e = FindRclone(dir);
    if (e.empty() && err) *err = "rclone 을 풀지 못함 (tar " + std::to_string((int)rc) + ")";
    return e;
}
static std::wstring RcloneConf() { return RcloneDir() + L"\\rclone.conf"; }
// 원드라이브: rclone 의 드라이브 고르기는 개인 계정에서 숨은 보조 공간(b!…)을 골라
// "ObjectHandle is Invalid" 로 끝없이 돌므로, 로그인(authorize)만 rclone 에 맡기고
// 진짜 드라이브(/me/drive)는 직접 물어 설정에 씀
static bool OneDriveCreate(const std::wstring& exe, const std::string& remote, const std::wstring& log, std::string* err) {
    std::wstring cmd = L"\"" + exe + L"\" authorize onedrive";
    {
        std::string t = ReadTail(RcloneDir() + L"\\client-onedrive.txt", 4096);
        std::string id = t.substr(0, t.find_first_of("\r\n")), rest = t.size() > id.size() ? t.substr(id.size()) : "";
        size_t a = rest.find_first_not_of("\r\n"); std::string sec = a == std::string::npos ? "" : rest.substr(a, rest.find_first_of("\r\n", a) - a);
        if (!id.empty()) cmd += L" " + W(id) + (sec.empty() ? L"" : L" " + W(sec));
    }
    DWORD rc = RunHidden(cmd, true, log, nullptr, 600000);
    std::string out = ReadTail(log, 65536);
    DeleteFileW(log.c_str());   // token 이 찍혀 있음
    if (rc != 0) { if (err) *err = rc == (DWORD)-2 ? "10분 안에 로그인을 마치지 않음" : "로그인하지 못함: " + out.substr(out.size() > 300 ? out.size() - 300 : 0); return false; }
    size_t b = out.find('{'), e = out.rfind('}');
    json tok = b != std::string::npos && e > b ? json::parse(out.substr(b, e - b + 1), nullptr, false) : json();
    if (!tok.is_object() || !tok.contains("access_token")) { if (err) *err = "로그인 결과(token)를 읽지 못함"; return false; }
    Http g(L"https://graph.microsoft.com", tok.value("access_token", std::string()));
    Resp r = g.Req(L"GET", "/v1.0/me/drive", {}, nullptr, 30);
    json d = r.ok() ? json::parse(r.body, nullptr, false) : json();
    std::string id = d.is_object() ? d.value("id", std::string()) : "", dtype = d.is_object() ? d.value("driveType", std::string("personal")) : "";
    if (id.empty()) { if (err) *err = "원드라이브를 찾지 못함 (" + (r.error.empty() ? std::to_string(r.status) : r.error) + ")"; return false; }
    // 같은 이름이 남아 있으면 지우고 새로 씀
    RunHidden(L"\"" + exe + L"\" config delete " + W(remote) + L" --config \"" + RcloneConf() + L"\"", true, L"", nullptr, 20000);
    std::string sec = "\r\n[" + remote + "]\r\ntype = onedrive\r\ntoken = " + tok.dump() + "\r\ndrive_id = " + id + "\r\ndrive_type = " + dtype + "\r\n";
    HANDLE h = CreateFileW(RcloneConf().c_str(), FILE_APPEND_DATA, FILE_SHARE_READ, nullptr, OPEN_ALWAYS, 0, nullptr);
    if (h == INVALID_HANDLE_VALUE) { if (err) *err = "rclone 설정 파일에 쓰지 못함"; return false; }
    DWORD w = 0; BOOL ok = WriteFile(h, sec.data(), (DWORD)sec.size(), &w, nullptr); CloseHandle(h);
    if (!ok) { if (err) *err = "rclone 설정 파일에 쓰지 못함"; return false; }
    return true;
}
bool RcloneCreate(const std::string& remote, const std::string& type, std::string* err) {
    std::wstring exe = RcloneExe(true, err);
    if (exe.empty()) return false;
    std::lock_guard<std::mutex> g(g_rcMu);
    std::wstring log = RcloneDir() + L"\\config-" + W(remote) + L".log";
    // 브라우저가 열리고, 로그인·허용을 마치면 끝남 (최대 10분)
    std::wstring cmd = L"\"" + exe + L"\" config create " + W(remote) + L" " + W(type) + (type == "drive" ? L" scope=drive" : L"");
    // 내 전용 앱 열쇠가 있으면 씀 (rclone 공용 열쇠는 구글이 신규 로그인을 자주 막음)
    // client-<type>.txt : 첫 줄 client_id, 둘째 줄 client_secret
    {
        std::string t = ReadTail(RcloneDir() + L"\\client-" + W(type) + L".txt", 4096), id, sec;
        size_t a = 0;
        auto line = [&](std::string& o) { size_t b = t.find('\n', a); o = t.substr(a, b == std::string::npos ? std::string::npos : b - a);
            while (!o.empty() && (o.back() == '\r' || o.back() == ' ')) o.pop_back(); a = b == std::string::npos ? t.size() : b + 1; };
        line(id); line(sec);
        if (!id.empty()) cmd += L" client_id=" + W(id) + (sec.empty() ? L"" : L" client_secret=" + W(sec));
    }
    cmd += L" --config \"" + RcloneConf() + L"\"";
    if (type == "onedrive") return OneDriveCreate(exe, remote, log, err);
    DWORD rc = RunHidden(cmd, true, log, nullptr, 600000);
    if (rc != 0) {
        if (err) { std::string t = ReadTail(log, 400); *err = rc == (DWORD)-2 ? "10분 안에 로그인을 마치지 않음" : "로그인하지 못함" + (t.empty() ? "" : ": " + t); }
        RcloneDelete(remote);
        DeleteFileW(log.c_str());
        return false;
    }
    DeleteFileW(log.c_str());   // 성공하면 rclone 이 받은 열쇠(token)까지 찍어 두므로 지움
    return true;
}
void RcloneDelete(const std::string& remote) {
    std::wstring exe = FindRclone(RcloneDir());
    if (!exe.empty()) RunHidden(L"\"" + exe + L"\" config delete " + W(remote) + L" --config \"" + RcloneConf() + L"\"", true, L"", nullptr, 20000);
}

// 열린 파일 하나 (같은 파일을 여러 번 열면 함께 씀)
struct FileObj {
    std::string path;
    bool dir = false;
    std::mutex m;
    HANDLE tmp = INVALID_HANDLE_VALUE;   // 고치는 중이면 PC 임시 파일 (내용 전체)
    std::wstring tmpPath;
    bool dirty = false, isNew = false, deleted = false;
    int64_t size = 0, mtime = 0;
    uint64_t ino = 0;
    int refs = 0;
    // 읽기 조각 (가장 최근에 받은 것) — 차례로 읽으면 조각을 키움
    int64_t cOff = -1, nextOff = -1, chunk = 1 << 20;
    std::string cBuf;
};
struct Handle { std::shared_ptr<FileObj> fo; PVOID dirBuf = nullptr; };

struct WebDrive::Impl {
    WebDriveCfg c;
    WebDrive* owner;
    Http http, poll, up;
    // 휴대폰과 같은 와이파이: 휴대폰이 맨 위 목록에 실어 보낸 주소(direct)로 NAS 를 거치지 않고 바로 주고받음
    std::mutex dmu; std::shared_ptr<Http> dHttp, dUp; std::string dAddr;
    std::atomic<bool> direct{false}; std::atomic<uint64_t> directRetry{0};
    FSP_FILE_SYSTEM* fs = nullptr;
    std::atomic<bool> stop{false}, mounted{false}, online{false}, loaded{false};
    std::atomic<int> uploading{0};
    std::atomic<uint64_t> total{0}, freeB{0};
    std::thread th;
    HANDLE wake = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    std::shared_mutex tmu;                              // 목록 보호
    std::unordered_map<std::string, Node> nodes;
    std::string epoch; int64_t seq = 0;
    std::mutex omu;                                     // 열린 파일 보호
    std::unordered_map<std::string, std::shared_ptr<FileObj>> open;
    std::vector<std::shared_ptr<FileObj>> pending;      // 닫았는데 아직 못 올린 파일 (다시 시도)
    PSECURITY_DESCRIPTOR sd = nullptr; ULONG sdLen = 0;
    std::atomic<uint64_t> tmpSeq{0};
    // 웹 폴더 (서버의 root 가 ~이름): 서버에 전체 목록·변경 기록이 없음 → 폴더를 열 때 그 폴더만 받음 (잠깐 기억)
    bool lazy = false;
    static constexpr uint64_t kFresh = 15000;   // 받은 목록을 믿는 시간 (ms)

    Impl(WebDriveCfg cfg, WebDrive* o) : c(std::move(cfg)), owner(o), http(c.serverUrl, c.token), poll(c.serverUrl, c.token), up(c.serverUrl, c.token) {
        lazy = !c.name.empty() && c.name[0] == '~';
        ConvertStringSecurityDescriptorToSecurityDescriptorW(L"O:BAG:BAD:P(A;;FA;;;SY)(A;;FA;;;BA)(A;;FA;;;WD)", SDDL_REVISION_1, &sd, &sdLen);
        nodes[""].e.d = true;
        CreateDirectoryW(c.cacheDir.c_str(), nullptr);
    }
    ~Impl() { if (sd) LocalFree(sd); if (wake) CloseHandle(wake); }

    void Ev(const char* k, const std::string& p, const std::string& x = "") {
        LOG("[%s · 웹드라이브] %s  %s%s", c.name.c_str(), k, p.c_str(), x.empty() ? "" : ("  (" + x + ")").c_str());
        if (owner->onEvent) owner->onEvent(k, p, x);
    }
    // 휴대폰이면 바로 닿는 길을 먼저, 끊기면 NAS 중계로 (그 뒤 1분 동안은 중계만)
    template <class F> Resp Via(F f, bool upload = false) {
        if (IsPhone() && direct) {
            std::shared_ptr<Http> h;
            { std::lock_guard<std::mutex> g(dmu); h = upload ? dUp : dHttp; }
            if (h) {
                Resp r = f(*h);
                if (r.status != 0 || stop) return r;
                direct = false; directRetry = GetTickCount64() + 60000;
                Ev("📶 휴대폰과 바로 연결 끊김 → NAS 거쳐서", dAddr, r.error);
            }
        }
        return f(upload ? up : http);
    }
    // 맨 위 목록의 direct {addr, key}: 처음 보거나 다시 해 볼 때가 되면 닿는지 확인하고 바로 연결로 바꿈
    void TryDirect(const json& d) {
        if (!d.is_object()) return;
        std::string addr = d.value("addr", std::string()), key = d.value("key", std::string());
        if (addr.empty() || key.empty()) return;
        if (direct && addr == dAddr) return;
        if (!direct && addr == dAddr && GetTickCount64() < directRetry) return;
        auto h = std::make_shared<Http>(W("http://" + addr), key);
        Resp r = h->Req(L"GET", "/v1/ping", {}, nullptr, 3);
        { std::lock_guard<std::mutex> g(dmu); dAddr = addr; }
        if (!r.ok()) { direct = false; directRetry = GetTickCount64() + 60000; return; }
        { std::lock_guard<std::mutex> g(dmu); dHttp = h; dUp = std::make_shared<Http>(W("http://" + addr), key); }
        direct = true;
        Ev("📶 휴대폰과 바로 연결 (같은 와이파이)", addr);
    }
    static NTSTATUS NetErr(const Resp& r) {
        if (r.status == 404) return STATUS_OBJECT_NAME_NOT_FOUND;
        if (r.status == 409) return STATUS_OBJECT_NAME_COLLISION;
        if (r.status == 403 || r.status == 401) return STATUS_ACCESS_DENIED;
        if (r.status == 0) return STATUS_NETWORK_UNREACHABLE;
        return STATUS_UNEXPECTED_NETWORK_ERROR;
    }

    // ---------- 목록 ----------
    void PutLocked(const std::string& p, const Ent& e) {
        if (p.empty()) return;
        std::string par = Parent(p);
        if (!nodes.count(par)) { Ent pe; pe.d = true; PutLocked(par, pe); }
        nodes[p].e = e;
        nodes[par].kids.insert(Leaf(p));
    }
    void DelLocked(const std::string& p) {
        auto it = nodes.find(p);
        if (it == nodes.end() || p.empty()) return;
        std::vector<std::string> ks(it->second.kids.begin(), it->second.kids.end());
        for (auto& k : ks) DelLocked(Join(p, k));
        nodes.erase(p);
        auto pi = nodes.find(Parent(p));
        if (pi != nodes.end()) pi->second.kids.erase(Leaf(p));
    }
    void Put(const std::string& p, const Ent& e) { std::unique_lock<std::shared_mutex> g(tmu); PutLocked(p, e); }
    void Del(const std::string& p) { std::unique_lock<std::shared_mutex> g(tmu); DelLocked(p); }
    // 대소문자를 가리지 않고 찾아 NAS 의 실제 이름으로
    bool ResolveLocked(const std::string& rel, std::string* out) {
        std::string cur;
        for (size_t i = 0; i < rel.size();) {
            size_t j = rel.find('/', i); if (j == std::string::npos) j = rel.size();
            std::string comp = rel.substr(i, j - i);
            auto it = nodes.find(cur);
            if (it == nodes.end() || !it->second.e.d) return false;
            std::string hit;
            if (it->second.kids.count(comp)) hit = comp;
            else for (auto& k : it->second.kids) if (EqNoCase(k, comp)) { hit = k; break; }
            if (hit.empty()) return false;
            cur = Join(cur, hit);
            i = j + 1;
        }
        *out = cur;
        return true;
    }
    bool Lookup(const std::string& rel, std::string* p, Ent* e) {
        std::shared_lock<std::shared_mutex> g(tmu);
        if (!ResolveLocked(rel, p)) return false;
        *e = nodes[*p].e;
        return true;
    }
    NTSTATUS NotFound(const std::string& rel) {
        std::shared_lock<std::shared_mutex> g(tmu);
        std::string par;
        return ResolveLocked(Parent(rel), &par) ? STATUS_OBJECT_NAME_NOT_FOUND : STATUS_OBJECT_PATH_NOT_FOUND;
    }
    // 탐색기에 보일 이름: 지정한 이름, 없으면 연결 이름(웹 폴더는 ~ 뺌)
    // 휴대폰 (~phone:이름): 휴대폰 Mydrive 앱이 NAS 를 거쳐 답함 (server/phonerelay.go)
    bool IsPhone() const { return c.name.rfind("~phone:", 0) == 0; }
    // 구글 드라이브·원드라이브 (~rc:<종류>:<rclone 이름>): rclone mount 를 뒤에서 돌림
    bool IsRclone() const { return c.name.rfind("~rc:", 0) == 0; }
    std::string RcType() const { size_t a = c.name.find(':', 4); return a == std::string::npos ? "" : c.name.substr(4, a - 4); }
    std::string RcRemote() const { size_t a = c.name.find(':', 4); return a == std::string::npos ? "" : c.name.substr(a + 1); }
    HANDLE rproc = nullptr;
    int rcPort() const { uint32_t h = 2166136261u; for (char ch : c.name) h = (h ^ (uint8_t)ch) * 16777619u; return 45000 + (int)(h % 4000); }
    void RcQuit() {   // 고치던 파일을 마저 올리고 끝내라고 (안 되면 강제로)
        if (!rproc) return;
        if (WaitForSingleObject(rproc, 0) == WAIT_TIMEOUT) {
            Http h(L"http://127.0.0.1:" + std::to_wstring(rcPort()), ""); h.plain = true;
            h.Req(L"POST", "/core/quit", {}, nullptr, 5);
            if (WaitForSingleObject(rproc, 20000) == WAIT_TIMEOUT) TerminateProcess(rproc, 1);
        }
        CloseHandle(rproc); rproc = nullptr;
    }
    bool DriveThere() const { return c.mount.size() == 2 && iswalpha(c.mount[0]) && (GetLogicalDrives() & (1u << (towupper(c.mount[0]) - L'A'))); }
    void RunRclone() {
        int fail = 0;
        std::wstring log = RcloneDir() + L"\\mount-" + W(RcRemote()) + L".log";
        while (!stop) {
            std::string err;
            std::wstring exe = RcloneExe(true, &err);
            if (exe.empty()) { if (fail++ == 0) Ev("웹드라이브 붙이기 실패", c.name, err); WaitForSingleObject(wake, 30000); continue; }
            // rclone 도 WinFsp 로 드라이브를 만듦 — 없으면 15초마다 헛도는 대신 설치를 기다림
            if (!LoadWinFsp()) { if (fail++ == 0) Ev("웹드라이브 붙이기 실패", c.name, "WinFsp 가 설치되어 있지 않음 — 설정 → 웹드라이브 작업에서 [WinFsp 설치]"); WaitForSingleObject(wake, 60000); continue; }
            if (DriveThere()) { if (fail++ % 20 == 0) Ev("웹드라이브 붙이기 실패", c.name, U(c.mount) + " 문자를 이미 다른 드라이브가 씀"); WaitForSingleObject(wake, 15000); continue; }
            std::wstring cache = RcloneDir() + L"\\cache";
            std::wstring cmd = L"\"" + exe + L"\" mount " + W(RcRemote()) + L": " + c.mount +
                L" --config \"" + RcloneDir() + L"\\rclone.conf\" --vfs-cache-mode full --cache-dir \"" + cache + L"\"" +
                L" --volname \"" + Display() + L"\" --dir-cache-time 5m --poll-interval 1m --vfs-cache-max-age 24h" +
                L" --rc --rc-addr 127.0.0.1:" + std::to_wstring(rcPort()) + L" --rc-no-auth --log-file \"" + log + L"\" --log-level NOTICE";
            if (RunHidden(cmd, false, L"", &rproc) == (DWORD)-1 || !rproc) { if (fail++ == 0) Ev("웹드라이브 붙이기 실패", c.name, "rclone 을 실행하지 못함"); WaitForSingleObject(wake, 15000); continue; }
            // 드라이브가 보일 때까지 (최대 30초)
            for (int k = 0; k < 60 && !stop && !DriveThere() && WaitForSingleObject(rproc, 0) == WAIT_TIMEOUT; k++) WaitForSingleObject(wake, 500);
            if (DriveThere()) {
                mounted = true; online = true; fail = 0;
                SetExplorerLabel(Share()); DriveIcon(true);
                Ev("🔗 웹드라이브 붙임", c.name, U(c.mount));
                HANDLE hs[2] = {rproc, wake};
                while (!stop) {
                    DWORD w = WaitForMultipleObjects(2, hs, FALSE, 5000);
                    if (w == WAIT_OBJECT_0) break;   // rclone 이 끝남
                    // 올리는 중인 파일 수 (rclone 의 vfs/stats)
                    Http h(L"http://127.0.0.1:" + std::to_wstring(rcPort()), ""); h.plain = true;
                    std::string body = "{}";
                    Resp r = h.Req(L"POST", "/vfs/stats", {}, &body, 3);
                    json j = r.ok() ? json::parse(r.body, nullptr, false) : json();
                    if (j.is_object() && j.contains("diskCache")) uploading = j["diskCache"].value("uploadsInProgress", 0) + j["diskCache"].value("uploadsQueued", 0);
                }
            }
            if (stop) break;
            mounted = false; online = false; uploading = 0;
            std::string t = ReadTail(log, 300);
            Ev("웹드라이브 끊김 — 잠시 뒤 다시 붙임", c.name, t);
            RcQuit();
            WaitForSingleObject(wake, 15000);
        }
    }
    std::string Bare() const { return IsPhone() ? c.name.substr(7) : IsRclone() ? RcRemote() : lazy ? c.name.substr(1) : c.name; }
    std::wstring Display() const {
        if (!c.label.empty()) return c.label;
        if (IsRclone()) return RcType() == "drive" ? L"Google Drive" : RcType() == "onedrive" ? L"OneDrive" : W(RcRemote());
        return W(Bare()) + (IsPhone() ? L" 휴대폰" : L"");
    }
    // 네트워크 드라이브 주소 \\mydrive\<이름> 의 이름 (':' 등 쓸 수 없는 글자는 바꿈)
    std::wstring Share() const { std::wstring s = W((IsPhone() ? "phone-" : IsRclone() ? "cloud-" : "") + Bare()); for (auto& ch : s) if (wcschr(L":\\/*?\"<>|", ch)) ch = L'_'; return s; }
    // 드라이브 문자로 붙인 네트워크 드라이브는 탐색기가 이름을 레지스트리에서 읽음 (MountPoints2\##mydrive#이름 → _LabelFromReg)
    // 휴대폰 드라이브는 탐색기에서 휴대폰 그림으로 (이 사용자만: HKCU\Software\Classes\Applications\Explorer.exe\Drives\P\DefaultIcon)
    //   그림은 Mydrive.exe 안의 301번 아이콘. 떼면 지움 (같은 문자를 다른 드라이브가 쓸 때 휴대폰 그림이 남지 않게)
    void DriveIcon(bool on) {
        int res = IsPhone() ? 301 : IsRclone() ? (RcType() == "drive" ? 302 : 303) : 0;   // 휴대폰 · 구글 드라이브 · 원드라이브 그림
        if (!res || c.mount.size() < 1 || !iswalpha(c.mount[0])) return;
        std::wstring key = std::wstring(L"Software\\Classes\\Applications\\Explorer.exe\\Drives\\") + (wchar_t)towupper(c.mount[0]);
        if (on) {
            wchar_t exe[MAX_PATH]; GetModuleFileNameW(nullptr, exe, MAX_PATH);
            std::wstring v = std::wstring(exe) + L",-" + std::to_wstring(res);
            HKEY k;
            if (RegCreateKeyExW(HKEY_CURRENT_USER, (key + L"\\DefaultIcon").c_str(), 0, nullptr, 0, KEY_SET_VALUE, nullptr, &k, nullptr) == ERROR_SUCCESS) {
                RegSetValueExW(k, nullptr, 0, REG_SZ, (const BYTE*)v.c_str(), (DWORD)((v.size() + 1) * sizeof(wchar_t)));
                RegCloseKey(k);
            }
            // 이 PC 의 탐색기는 위(HKCU)를 무시하고 HKLM 의 DriveIcons 만 봄 (Z790 에서 확인)
            // → 다르면 관리자 승인을 한 번 받아 씀. 거절하면 이 문자는 다시 묻지 않음
            wchar_t L = (wchar_t)towupper(c.mount[0]);
            std::wstring lm = std::wstring(L"SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Explorer\\DriveIcons\\") + L + L"\\DefaultIcon";
            wchar_t cur[MAX_PATH * 2] = L""; DWORD cb = sizeof cur;
            bool same = RegGetValueW(HKEY_LOCAL_MACHINE, lm.c_str(), nullptr, RRF_RT_REG_SZ, nullptr, cur, &cb) == ERROR_SUCCESS && _wcsicmp(cur, v.c_str()) == 0;
            std::wstring asked = L"Software\\Mydrive\\DriveIconAsked";
            std::wstring name = std::wstring(1, L) + L"=" + v;
            DWORD one = 0, cb2 = sizeof one;
            bool askedBefore = RegGetValueW(HKEY_CURRENT_USER, asked.c_str(), name.c_str(), RRF_RT_REG_DWORD, nullptr, &one, &cb2) == ERROR_SUCCESS;
            if (!same && !askedBefore) {
                HKEY a; if (RegCreateKeyExW(HKEY_CURRENT_USER, asked.c_str(), 0, nullptr, 0, KEY_SET_VALUE, nullptr, &a, nullptr) == ERROR_SUCCESS) {
                    one = 1; RegSetValueExW(a, name.c_str(), 0, REG_DWORD, (const BYTE*)&one, sizeof one); RegCloseKey(a);
                }
                std::wstring args = L"add \"HKLM\\" + lm + L"\" /ve /d \"" + v + L"\" /f";
                SHELLEXECUTEINFOW se{sizeof se}; se.fMask = SEE_MASK_NOCLOSEPROCESS; se.lpVerb = L"runas"; se.lpFile = L"reg.exe"; se.lpParameters = args.c_str(); se.nShow = SW_HIDE;
                if (ShellExecuteExW(&se) && se.hProcess) { WaitForSingleObject(se.hProcess, 120000); CloseHandle(se.hProcess); }
            }
        } else RegDeleteTreeW(HKEY_CURRENT_USER, key.c_str());
        SHChangeNotify(SHCNE_ASSOCCHANGED, SHCNF_IDLIST, nullptr, nullptr);
    }
    void SetExplorerLabel(const std::wstring& share) {
        std::wstring key = L"Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\MountPoints2\\##mydrive#" + share;
        HKEY k;
        if (RegCreateKeyExW(HKEY_CURRENT_USER, key.c_str(), 0, nullptr, 0, KEY_SET_VALUE, nullptr, &k, nullptr) != ERROR_SUCCESS) return;
        std::wstring v = Display();
        RegSetValueExW(k, L"_LabelFromReg", 0, REG_SZ, (const BYTE*)v.c_str(), (DWORD)((v.size() + 1) * sizeof(wchar_t)));
        RegCloseKey(k);
    }

    // ---------- 웹 폴더: 폴더 하나의 목록 받기 ----------
    bool LoadDir(const std::string& dir) {
        Resp r = Via([&](Http& h) { return h.Req(L"GET", "/v1/list", {{"root", c.name}, {"path", dir}}, nullptr, 60); });
        if (!r.ok()) { if (r.status == 0) online = false; return false; }
        json j = json::parse(r.body, nullptr, false);
        if (j.is_discarded() || !j["entries"].is_array()) return false;
        if (IsPhone() && dir.empty() && j.contains("direct")) TryDirect(j["direct"]);
        online = true;
        std::vector<std::pair<std::string, Ent>> es;
        for (auto& x : j["entries"]) {
            std::string n = Leaf(x.value("p", std::string()));
            if (n.empty()) continue;
            std::string p = Join(dir, n);
            if (!Hidden(p)) es.push_back({p, FromJ(x)});
        }
        std::set<std::string> openNew;   // 막 만들어 아직 올리지 않은 파일은 목록에 없어도 남김
        { std::lock_guard<std::mutex> g(omu); for (auto& [k, fo] : open) if (fo->isNew && Parent(k) == dir) openNew.insert(Leaf(k)); }
        std::unique_lock<std::shared_mutex> g(tmu);
        auto it = nodes.find(dir);
        if (it == nodes.end()) { Ent de; de.d = true; PutLocked(dir, de); it = nodes.find(dir); }
        std::set<std::string> now;
        for (auto& [p, e] : es) now.insert(Leaf(p));
        std::vector<std::string> gone;
        for (auto& k : it->second.kids) if (!now.count(k) && !openNew.count(k)) gone.push_back(k);
        for (auto& k : gone) DelLocked(Join(dir, k));
        for (auto& [p, e] : es) {
            auto ci = nodes.find(p);
            if (ci != nodes.end() && ci->second.e.d && !e.d) { ci->second.kids.clear(); ci->second.loadedAt = 0; }
            PutLocked(p, e);
        }
        nodes[dir].loadedAt = GetTickCount64();
        return true;
    }
    bool StaleLocked(const std::string& dir) {
        auto it = nodes.find(dir);
        return it != nodes.end() && it->second.e.d && (it->second.loadedAt == 0 || GetTickCount64() - it->second.loadedAt > kFresh);
    }
    // rel 까지 가는 길의 폴더 목록을 받아 둠 (self = rel 이 폴더면 그 안도). 동기화 폴더면 할 일 없음
    void Ensure(const std::string& rel, bool self) {
        if (!lazy) return;
        std::string cur;
        for (size_t i = 0;;) {
            bool stale; { std::shared_lock<std::shared_mutex> g(tmu); stale = StaleLocked(cur); }
            bool last = i >= rel.size();
            if (stale && (!last || self || cur.empty())) LoadDir(cur);
            if (last) return;
            size_t j = rel.find('/', i); if (j == std::string::npos) j = rel.size();
            std::string comp = rel.substr(i, j - i), hit;
            {
                std::shared_lock<std::shared_mutex> g(tmu);
                auto it = nodes.find(cur);
                if (it == nodes.end()) return;
                if (it->second.kids.count(comp)) hit = comp;
                else for (auto& k : it->second.kids) if (EqNoCase(k, comp)) { hit = k; break; }
                if (hit.empty()) return;
                cur = Join(cur, hit);
                if (!nodes[cur].e.d) return;
            }
            i = j + 1;
        }
    }

    // 옮기기·이름 바꾸기: 아래 항목까지 새 이름으로
    void MoveTree(const std::string& from, const std::string& to) {
        std::unique_lock<std::shared_mutex> g(tmu);
        std::vector<std::pair<std::string, Ent>> sub;
        std::vector<std::string> st{from};
        while (!st.empty()) {
            std::string p = st.back(); st.pop_back();
            auto it = nodes.find(p); if (it == nodes.end()) continue;
            sub.push_back({p, it->second.e});
            for (auto& k : it->second.kids) st.push_back(Join(p, k));
        }
        DelLocked(from);
        std::sort(sub.begin(), sub.end(), [](auto& a, auto& b) { return a.first.size() < b.first.size(); });
        for (auto& [p, e] : sub) PutLocked(to + p.substr(from.size()), e);
    }

    // ---------- 열린 파일 ----------
    std::shared_ptr<FileObj> Acquire(const std::string& p, const Ent& e) {
        std::lock_guard<std::mutex> g(omu);
        auto it = open.find(p);
        if (it != open.end()) { it->second->refs++; return it->second; }
        auto fo = std::make_shared<FileObj>();
        fo->path = p; fo->dir = e.d; fo->size = e.s; fo->mtime = e.m ? e.m : NowNs(); fo->ino = e.i; fo->refs = 1;
        open[p] = fo;
        return fo;
    }
    void RekeyOpen(const std::string& from, const std::string& to) {
        std::lock_guard<std::mutex> g(omu);
        std::vector<std::pair<std::string, std::shared_ptr<FileObj>>> mv;
        for (auto it = open.begin(); it != open.end();) {
            if (it->first == from || Under(it->first, from)) { mv.push_back(*it); it = open.erase(it); }
            else ++it;
        }
        for (auto& [k, fo] : mv) { std::string nk = to + k.substr(from.size()); fo->path = nk; open[nk] = fo; }
    }
    bool NewTmp(FileObj& fo, bool create) {
        wchar_t n[64]; swprintf(n, 64, L"\\wd-%u-%llu.tmp", GetCurrentProcessId(), (unsigned long long)++tmpSeq);
        fo.tmpPath = c.cacheDir + n;
        fo.tmp = CreateFileW(fo.tmpPath.c_str(), GENERIC_READ | GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, nullptr,
                             create ? CREATE_ALWAYS : OPEN_EXISTING, FILE_ATTRIBUTE_TEMPORARY, nullptr);
        return fo.tmp != INVALID_HANDLE_VALUE;
    }
    // 쓰기 전에: 내용 전체를 PC 임시 파일로 (새 파일이거나 통째로 덮어쓰면 받지 않음)
    NTSTATUS EnsureTmp(FileObj& fo, bool needContent) {
        if (fo.tmp != INVALID_HANDLE_VALUE) return STATUS_SUCCESS;
        if (!needContent || fo.isNew || fo.size == 0) return NewTmp(fo, true) ? STATUS_SUCCESS : FspNtStatusFromWin32(GetLastError());
        wchar_t n[64]; swprintf(n, 64, L"\\wd-%u-%llu.tmp", GetCurrentProcessId(), (unsigned long long)++tmpSeq);
        std::wstring path = c.cacheDir + n;
        Resp r = Via([&](Http& h) { return h.Download("/v1/file", {{"root", c.name}, {"path", fo.path}}, path); });
        if (!r.ok()) { Ev("받기 실패", fo.path, "고치려고 받는 중 — " + (r.error.empty() ? std::to_string(r.status) : r.error)); return NetErr(r); }
        SetFileAttributesW(path.c_str(), FILE_ATTRIBUTE_TEMPORARY);
        fo.tmpPath = path;
        fo.tmp = CreateFileW(path.c_str(), GENERIC_READ | GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, nullptr, OPEN_EXISTING, 0, nullptr);
        if (fo.tmp == INVALID_HANDLE_VALUE) return FspNtStatusFromWin32(GetLastError());
        LARGE_INTEGER sz; GetFileSizeEx(fo.tmp, &sz); fo.size = sz.QuadPart;
        return STATUS_SUCCESS;
    }
    void DropTmp(FileObj& fo) {
        if (fo.tmp != INVALID_HANDLE_VALUE) { CloseHandle(fo.tmp); fo.tmp = INVALID_HANDLE_VALUE; }
        if (!fo.tmpPath.empty()) { DeleteFileW(fo.tmpPath.c_str()); fo.tmpPath.clear(); }
    }
    // 고친 파일을 NAS 로 올림 (fo.m 을 잡은 채로)
    bool UploadLocked(FileObj& fo) {
        if (!fo.dirty || fo.deleted || fo.tmp == INVALID_HANDLE_VALUE) return true;
        FlushFileBuffers(fo.tmp);
        uploading++;
        Resp r = Via([&](Http& h) { return h.Upload("/v1/file", {{"root", c.name}, {"path", fo.path}, {"mtime", std::to_string(fo.mtime)}}, fo.tmpPath); }, true);
        uploading--;
        if (!r.ok()) { Ev("올리기 실패", fo.path, (r.error.empty() ? std::to_string(r.status) : r.error) + " · 잠시 뒤 다시"); return false; }
        json j = json::parse(r.body, nullptr, false);
        Ent e; if (j.is_object()) e = FromJ(j); else { e.s = fo.size; e.m = fo.mtime; }
        Put(fo.path, e);
        fo.dirty = false; fo.isNew = false; fo.ino = e.i;
        Ev("↑ 올림", fo.path, std::to_string(e.s) + " B");
        return true;
    }
    void Release(const std::shared_ptr<FileObj>& fo) {
        bool last;
        {
            std::lock_guard<std::mutex> g(omu);
            last = --fo->refs == 0;
            if (last) { auto it = open.find(fo->path); if (it != open.end() && it->second == fo) open.erase(it); }
        }
        if (!last) return;
        std::lock_guard<std::mutex> g(fo->m);
        if (fo->dirty && !fo->deleted && !UploadLocked(*fo)) { std::lock_guard<std::mutex> g2(omu); pending.push_back(fo); SetEvent(wake); return; }
        DropTmp(*fo);
    }
    void RetryPending() {
        std::vector<std::shared_ptr<FileObj>> list;
        { std::lock_guard<std::mutex> g(omu); list.swap(pending); }
        for (auto& fo : list) {
            std::lock_guard<std::mutex> g(fo->m);
            if (UploadLocked(*fo)) DropTmp(*fo);
            else { std::lock_guard<std::mutex> g2(omu); pending.push_back(fo); }
        }
    }

    void Fill(const Ent& e, FSP_FSCTL_FILE_INFO* fi) {
        memset(fi, 0, sizeof *fi);
        fi->FileAttributes = e.d ? FILE_ATTRIBUTE_DIRECTORY : FILE_ATTRIBUTE_ARCHIVE;
        fi->FileSize = e.d ? 0 : (UINT64)e.s;
        fi->AllocationSize = (fi->FileSize + 4095) & ~4095ULL;
        UINT64 t = Ft(e.m ? e.m : NowNs());
        fi->CreationTime = fi->LastAccessTime = fi->LastWriteTime = fi->ChangeTime = t;
        fi->IndexNumber = e.i;
    }
    void FillFo(const FileObj& fo, FSP_FSCTL_FILE_INFO* fi) {
        Ent e; e.d = fo.dir; e.s = fo.size; e.m = fo.mtime; e.i = fo.ino;
        Fill(e, fi);
    }
    void SpaceRefresh() {
        Resp r = http.Req(L"GET", IsPhone() ? "/v1/phones" : lazy ? "/v1/webs" : "/v1/roots", {}, nullptr, 20);
        if (!r.ok()) return;
        json j = json::parse(r.body, nullptr, false);
        if (!j.is_array()) return;
        std::string me = Bare();
        for (auto& x : j) if (x.value("name", std::string()) == me) { total = x.value("total", (uint64_t)0); freeB = x.value("free", (uint64_t)0); }
    }

    // ---------- 목록 받기 · 변경 기다리기 ----------
    bool LoadSnapshot() {
        Resp r = http.Req(L"GET", "/v1/snapshot", {{"root", c.name}}, nullptr, 300);
        if (!r.ok()) return false;
        json j = json::parse(r.body, nullptr, false);
        if (j.is_discarded()) return false;
        std::unordered_map<std::string, Node> nn;
        nn[""].e.d = true;
        std::vector<std::pair<std::string, Ent>> es;
        for (auto& e : j["entries"]) { std::string p = e.value("p", std::string()); if (!p.empty() && !Hidden(p)) es.push_back({p, FromJ(e)}); }
        std::sort(es.begin(), es.end(), [](auto& a, auto& b) { return a.first < b.first; });
        {
            std::unique_lock<std::shared_mutex> g(tmu);
            nodes.swap(nn);
            for (auto& [p, e] : es) PutLocked(p, e);
            epoch = j.value("epoch", std::string()); seq = j.value("seq", (int64_t)0);
        }
        online = true;
        return true;
    }
    void Notify(const std::vector<std::pair<std::string, UINT32>>& ch) {
        if (!fs || ch.empty()) return;
        if (!NT_SUCCESS(FspFileSystemNotifyBegin(fs, 1000))) return;
        std::vector<UINT8> buf(sizeof(FSP_FSCTL_NOTIFY_INFO) + 1024 * sizeof(WCHAR));
        size_t n = 0;
        for (auto& [p, act] : ch) {
            if (++n > 500) break;
            std::wstring w = L"\\" + W(p); for (auto& x : w) if (x == L'/') x = L'\\';
            if (w.size() > 1000) continue;
            auto* ni = (FSP_FSCTL_NOTIFY_INFO*)buf.data();
            memset(ni, 0, sizeof *ni);
            ni->Size = (UINT16)(FIELD_OFFSET(FSP_FSCTL_NOTIFY_INFO, FileNameBuf) + w.size() * sizeof(WCHAR));
            ni->Filter = FILE_NOTIFY_CHANGE_FILE_NAME | FILE_NOTIFY_CHANGE_DIR_NAME | FILE_NOTIFY_CHANGE_SIZE | FILE_NOTIFY_CHANGE_LAST_WRITE;
            ni->Action = act;
            memcpy(ni->FileNameBuf, w.data(), w.size() * sizeof(WCHAR));
            FspFileSystemNotify(fs, ni, ni->Size);
        }
        FspFileSystemNotifyEnd(fs);
    }
    void PollOnce() {
        std::string ep; int64_t since;
        { std::shared_lock<std::shared_mutex> g(tmu); ep = epoch; since = seq; }
        Resp r = poll.Req(L"GET", "/v1/changes", {{"root", c.name}, {"epoch", ep}, {"since", std::to_string(since)}, {"wait", "50"}}, nullptr, 70);
        if (stop) return;
        if (!r.ok()) { online = false; WaitForSingleObject(wake, 5000); return; }
        online = true;
        json j = json::parse(r.body, nullptr, false);
        if (j.is_discarded()) return;
        if (j.value("reset", false)) { LoadSnapshot(); Notify({{"", FILE_ACTION_MODIFIED}}); return; }
        std::vector<std::pair<std::string, UINT32>> ch;
        {
            std::unique_lock<std::shared_mutex> g(tmu);
            for (auto& x : j["changes"]) {
                std::string p = x["e"].value("p", std::string());
                seq = std::max<int64_t>(seq, x.value("q", seq));
                if (p.empty() || Hidden(p)) continue;
                if (x.value("op", std::string()) == "put") {
                    Ent e = FromJ(x["e"]);
                    auto it = nodes.find(p);
                    bool fresh = it == nodes.end();
                    if (!fresh && it->second.e.s == e.s && it->second.e.m == e.m && it->second.e.d == e.d) { it->second.e.i = e.i; continue; }   // 우리가 방금 올린 것
                    PutLocked(p, e);
                    ch.push_back({p, (UINT32)(fresh ? FILE_ACTION_ADDED : FILE_ACTION_MODIFIED)});
                } else if (nodes.count(p)) {
                    DelLocked(p);
                    ch.push_back({p, (UINT32)FILE_ACTION_REMOVED});
                }
            }
            if (j["changes"].empty()) seq = std::max<int64_t>(seq, j.value("seq", seq));
        }
        Notify(ch);
    }

    // ---------- 붙이기 ----------
    bool Mount(std::string* err);
    void Unmount() {
        if (!fs) return;
        FspFileSystemStopDispatcher(fs);
        FspFileSystemDelete(fs);
        fs = nullptr;
        mounted = false;
    }
    void Run() {
        if (IsRclone()) { RunRclone(); return; }
        int fail = 0;
        uint64_t spaceAt = 0;
        while (!stop) {
            if (!loaded) {
                if (!(lazy ? LoadDir("") : LoadSnapshot())) {
                    online = false;
                    if (fail++ == 0) Ev("웹드라이브 연결 안 됨", c.name, "NAS 목록을 받지 못함 — 잠시 뒤 다시");
                    WaitForSingleObject(wake, 10000);
                    continue;
                }
                loaded = true; fail = 0;
            }
            if (!mounted) {
                std::string err;
                if (!Mount(&err)) {
                    if (fail++ % 20 == 0) Ev("웹드라이브 붙이기 실패", c.name, err);
                    WaitForSingleObject(wake, 15000);
                    continue;
                }
                mounted = true; fail = 0;
                Ev("🔗 웹드라이브 붙임", c.name, U(c.mount));
            }
            if (GetTickCount64() > spaceAt) { SpaceRefresh(); spaceAt = GetTickCount64() + 300000; }
            if (lazy) WaitForSingleObject(wake, 30000);   // 웹 폴더: 변경 기록 없음 (폴더를 열 때 새로 받음)
            else PollOnce();
            if (!stop) RetryPending();
        }
    }
};

// ---------- WinFsp 콜백 ----------
static WebDrive::Impl* I(FSP_FILE_SYSTEM* fs) { return (WebDrive::Impl*)fs->UserContext; }
static Handle* H(PVOID ctx) { return (Handle*)ctx; }
static NTSTATUS Impl_NetErr(const Resp& r) { return WebDrive::Impl::NetErr(r); }

static NTSTATUS GetVolumeInfo(FSP_FILE_SYSTEM* fs, FSP_FSCTL_VOLUME_INFO* vi) {
    auto* d = I(fs);
    uint64_t t = d->total, f = d->freeB;
    vi->TotalSize = t ? t : (1ULL << 44);
    vi->FreeSize = t ? f : (1ULL << 43);
    std::wstring l = d->Display();
    size_t n = std::min<size_t>(l.size(), 31);
    memcpy(vi->VolumeLabel, l.c_str(), n * sizeof(WCHAR));
    vi->VolumeLabelLength = (UINT16)(n * sizeof(WCHAR));
    return STATUS_SUCCESS;
}

static NTSTATUS GetSecurityByName(FSP_FILE_SYSTEM* fs, PWSTR fn, PUINT32 pAttr, PSECURITY_DESCRIPTOR sd, SIZE_T* pSd) {
    auto* d = I(fs);
    std::string rel = Rel(fn), p; Ent e;
    d->Ensure(rel, false);
    if (!d->Lookup(rel, &p, &e)) return d->NotFound(rel);
    if (pAttr) *pAttr = e.d ? FILE_ATTRIBUTE_DIRECTORY : FILE_ATTRIBUTE_ARCHIVE;
    if (pSd) {
        if (*pSd < d->sdLen) { *pSd = d->sdLen; return STATUS_BUFFER_OVERFLOW; }
        *pSd = d->sdLen;
        if (sd) memcpy(sd, d->sd, d->sdLen);
    }
    return STATUS_SUCCESS;
}

static NTSTATUS Create(FSP_FILE_SYSTEM* fs, PWSTR fn, UINT32 co, UINT32, UINT32, PSECURITY_DESCRIPTOR, UINT64, PVOID* pctx, FSP_FSCTL_FILE_INFO* fi) {
    auto* d = I(fs);
    std::string rel = Rel(fn), par;
    d->Ensure(Parent(rel), true);
    {
        std::shared_lock<std::shared_mutex> g(d->tmu);
        std::string x;
        if (d->ResolveLocked(rel, &x)) return STATUS_OBJECT_NAME_COLLISION;
        if (!d->ResolveLocked(Parent(rel), &par)) return STATUS_OBJECT_PATH_NOT_FOUND;
        if (!d->nodes[par].e.d) return STATUS_NOT_A_DIRECTORY;
    }
    std::string p = Join(par, Leaf(rel));
    if (Hidden(p)) return STATUS_OBJECT_NAME_INVALID;
    bool dir = (co & FILE_DIRECTORY_FILE) != 0;
    Ent e; e.d = dir; e.m = NowNs();
    if (dir) {
        Resp r = d->Via([&](Http& h) { return h.Req(L"POST", "/v1/mkdir", {{"root", d->c.name}, {"path", p}}); });
        if (!r.ok()) return Impl_NetErr(r);
        json j = json::parse(r.body, nullptr, false);
        if (!j.is_discarded()) e = FromJ(j);
        e.d = true;
        d->Put(p, e);
        d->Ev("↑ 폴더", p);
    } else d->Put(p, e);   // 닫을 때 올림 — 그동안 목록에는 0바이트로 보임
    auto fo = d->Acquire(p, e);
    if (!dir) {
        bool ok; DWORD er = 0;
        { std::lock_guard<std::mutex> g(fo->m); fo->isNew = true; fo->dirty = true; ok = d->NewTmp(*fo, true); if (!ok) { er = GetLastError(); fo->dirty = false; } }
        if (!ok) { d->Del(p); d->Release(fo); return FspNtStatusFromWin32(er); }
    }
    *pctx = new Handle{fo};
    d->FillFo(*fo, fi);
    return STATUS_SUCCESS;
}

static NTSTATUS Open(FSP_FILE_SYSTEM* fs, PWSTR fn, UINT32, UINT32, PVOID* pctx, FSP_FSCTL_FILE_INFO* fi) {
    auto* d = I(fs);
    std::string rel = Rel(fn), p; Ent e;
    d->Ensure(rel, false);
    if (!d->Lookup(rel, &p, &e)) return d->NotFound(rel);
    auto fo = d->Acquire(p, e);
    *pctx = new Handle{fo};
    std::lock_guard<std::mutex> g(fo->m);
    d->FillFo(*fo, fi);
    return STATUS_SUCCESS;
}

static NTSTATUS Overwrite(FSP_FILE_SYSTEM* fs, PVOID ctx, UINT32, BOOLEAN, UINT64, FSP_FSCTL_FILE_INFO* fi) {
    auto* d = I(fs); auto fo = H(ctx)->fo;
    std::lock_guard<std::mutex> g(fo->m);
    NTSTATUS s = d->EnsureTmp(*fo, false);
    if (!NT_SUCCESS(s)) return s;
    LARGE_INTEGER z{}; SetFilePointerEx(fo->tmp, z, nullptr, FILE_BEGIN); SetEndOfFile(fo->tmp);
    fo->size = 0; fo->dirty = true; fo->mtime = NowNs(); fo->cOff = -1; fo->cBuf.clear();
    d->FillFo(*fo, fi);
    return STATUS_SUCCESS;
}

static VOID Cleanup(FSP_FILE_SYSTEM* fs, PVOID ctx, PWSTR, ULONG flags) {
    auto* d = I(fs); auto fo = H(ctx)->fo;
    if (flags & FspCleanupDelete) {
        std::lock_guard<std::mutex> g(fo->m);
        if (!fo->isNew) {
            Resp r = d->Via([&](Http& h) { return h.Req(L"DELETE", "/v1/file", {{"root", d->c.name}, {"path", fo->path}}); });
            if (!r.ok() && r.status != 404) { d->Ev("지우기 실패", fo->path, r.error.empty() ? std::to_string(r.status) : r.error); return; }
            d->Ev("✕ NAS 휴지통으로", fo->path);
        }
        fo->deleted = true; fo->dirty = false;
        d->Del(fo->path);
        d->DropTmp(*fo);
        return;
    }
    if (!fo->dir) { std::lock_guard<std::mutex> g(fo->m); if (fo->dirty) d->UploadLocked(*fo); }
}

static VOID Close(FSP_FILE_SYSTEM* fs, PVOID ctx) {
    auto* d = I(fs); auto* h = H(ctx);
    if (h->dirBuf) FspFileSystemDeleteDirectoryBuffer(&h->dirBuf);
    d->Release(h->fo);
    delete h;
}

static NTSTATUS Read(FSP_FILE_SYSTEM* fs, PVOID ctx, PVOID buf, UINT64 off, ULONG len, PULONG pn) {
    auto* d = I(fs); auto fo = H(ctx)->fo;
    if (fo->dir) return STATUS_INVALID_DEVICE_REQUEST;
    std::lock_guard<std::mutex> g(fo->m);
    if (fo->tmp != INVALID_HANDLE_VALUE) {
        OVERLAPPED ov{}; ov.Offset = (DWORD)off; ov.OffsetHigh = (DWORD)(off >> 32);
        DWORD got = 0;
        if (!ReadFile(fo->tmp, buf, len, &got, &ov)) { DWORD e = GetLastError(); return e == ERROR_HANDLE_EOF ? STATUS_END_OF_FILE : FspNtStatusFromWin32(e); }
        *pn = got;
        return STATUS_SUCCESS;
    }
    if ((int64_t)off >= fo->size) return STATUS_END_OF_FILE;
    int64_t want = std::min<int64_t>(len, fo->size - (int64_t)off);
    if (fo->cOff >= 0 && (int64_t)off >= fo->cOff && (int64_t)off + want <= fo->cOff + (int64_t)fo->cBuf.size()) {
        memcpy(buf, fo->cBuf.data() + (off - fo->cOff), (size_t)want);
        *pn = (ULONG)want; fo->nextOff = off + want;
        return STATUS_SUCCESS;
    }
    fo->chunk = (int64_t)off == fo->nextOff ? std::min<int64_t>(fo->chunk * 2, 16 << 20) : (1 << 20);   // 차례로 읽으면 크게
    int64_t n = std::min<int64_t>(fo->size - (int64_t)off, std::max<int64_t>(want, fo->chunk));
    std::string data;
    Resp r = d->Via([&](Http& h) { return h.Range("/v1/file", {{"root", d->c.name}, {"path", fo->path}}, (int64_t)off, n, data); });
    if (!r.ok() || (int64_t)data.size() < want) {
        if (r.ok()) return STATUS_END_OF_FILE;   // 그사이 NAS 에서 줄어듦
        d->Ev("읽기 실패", fo->path, r.error.empty() ? std::to_string(r.status) : r.error);
        return Impl_NetErr(r);
    }
    fo->cOff = (int64_t)off; fo->cBuf.swap(data);
    memcpy(buf, fo->cBuf.data(), (size_t)want);
    *pn = (ULONG)want; fo->nextOff = off + want;
    return STATUS_SUCCESS;
}

static NTSTATUS Write(FSP_FILE_SYSTEM* fs, PVOID ctx, PVOID buf, UINT64 off, ULONG len, BOOLEAN toEnd, BOOLEAN constrained, PULONG pn, FSP_FSCTL_FILE_INFO* fi) {
    auto* d = I(fs); auto fo = H(ctx)->fo;
    if (fo->dir) return STATUS_INVALID_DEVICE_REQUEST;
    std::lock_guard<std::mutex> g(fo->m);
    NTSTATUS s = d->EnsureTmp(*fo, true);
    if (!NT_SUCCESS(s)) return s;
    if (constrained) {
        if ((int64_t)off >= fo->size) { *pn = 0; d->FillFo(*fo, fi); return STATUS_SUCCESS; }
        if ((int64_t)(off + len) > fo->size) len = (ULONG)(fo->size - (int64_t)off);
    }
    if (toEnd) off = (UINT64)fo->size;
    OVERLAPPED ov{}; ov.Offset = (DWORD)off; ov.OffsetHigh = (DWORD)(off >> 32);
    DWORD w = 0;
    if (!WriteFile(fo->tmp, buf, len, &w, &ov)) return FspNtStatusFromWin32(GetLastError());
    fo->size = std::max<int64_t>(fo->size, (int64_t)off + w);
    fo->dirty = true; fo->mtime = NowNs(); fo->cOff = -1; fo->cBuf.clear();
    *pn = w;
    d->FillFo(*fo, fi);
    return STATUS_SUCCESS;
}

static NTSTATUS Flush(FSP_FILE_SYSTEM* fs, PVOID ctx, FSP_FSCTL_FILE_INFO* fi) {
    if (!ctx) return STATUS_SUCCESS;   // 볼륨 전체
    auto* d = I(fs); auto fo = H(ctx)->fo;
    std::lock_guard<std::mutex> g(fo->m);
    if (fo->tmp != INVALID_HANDLE_VALUE) FlushFileBuffers(fo->tmp);
    d->FillFo(*fo, fi);
    return STATUS_SUCCESS;
}

static NTSTATUS GetFileInfo(FSP_FILE_SYSTEM* fs, PVOID ctx, FSP_FSCTL_FILE_INFO* fi) {
    auto* d = I(fs); auto fo = H(ctx)->fo;
    std::lock_guard<std::mutex> g(fo->m);
    d->FillFo(*fo, fi);
    return STATUS_SUCCESS;
}

static NTSTATUS SetBasicInfo(FSP_FILE_SYSTEM* fs, PVOID ctx, UINT32, UINT64, UINT64, UINT64 wt, UINT64, FSP_FSCTL_FILE_INFO* fi) {
    auto* d = I(fs); auto fo = H(ctx)->fo;
    std::lock_guard<std::mutex> g(fo->m);
    if (wt && !fo->dir) fo->mtime = FtNs(wt);   // 복사할 때 원래 수정 시각 → 올릴 때 그대로
    d->FillFo(*fo, fi);
    return STATUS_SUCCESS;
}

static NTSTATUS SetFileSize(FSP_FILE_SYSTEM* fs, PVOID ctx, UINT64 ns, BOOLEAN alloc, FSP_FSCTL_FILE_INFO* fi) {
    auto* d = I(fs); auto fo = H(ctx)->fo;
    if (fo->dir) return STATUS_INVALID_DEVICE_REQUEST;
    std::lock_guard<std::mutex> g(fo->m);
    if ((alloc && (int64_t)ns >= fo->size) || ((int64_t)ns == fo->size && fo->tmp == INVALID_HANDLE_VALUE)) { d->FillFo(*fo, fi); return STATUS_SUCCESS; }
    NTSTATUS s = d->EnsureTmp(*fo, ns > 0);
    if (!NT_SUCCESS(s)) return s;
    LARGE_INTEGER li; li.QuadPart = (LONGLONG)ns;
    if (!SetFilePointerEx(fo->tmp, li, nullptr, FILE_BEGIN) || !SetEndOfFile(fo->tmp)) return FspNtStatusFromWin32(GetLastError());
    fo->size = (int64_t)ns; fo->dirty = true; fo->mtime = NowNs(); fo->cOff = -1; fo->cBuf.clear();
    d->FillFo(*fo, fi);
    return STATUS_SUCCESS;
}

static NTSTATUS CanDelete(FSP_FILE_SYSTEM* fs, PVOID ctx, PWSTR) {
    auto* d = I(fs); auto fo = H(ctx)->fo;
    if (!fo->dir) return STATUS_SUCCESS;
    if (d->lazy) d->LoadDir(fo->path);   // 안이 비었는지 NAS 에서 확인
    std::shared_lock<std::shared_mutex> g(d->tmu);
    auto it = d->nodes.find(fo->path);
    return it != d->nodes.end() && !it->second.kids.empty() ? STATUS_DIRECTORY_NOT_EMPTY : STATUS_SUCCESS;
}

static NTSTATUS Rename(FSP_FILE_SYSTEM* fs, PVOID ctx, PWSTR, PWSTR newFn, BOOLEAN replace) {
    auto* d = I(fs); auto fo = H(ctx)->fo;
    std::string src = fo->path, nrel = Rel(newFn), npar, dst, exists;
    d->Ensure(Parent(nrel), true);
    {
        std::shared_lock<std::shared_mutex> g(d->tmu);
        if (!d->ResolveLocked(Parent(nrel), &npar)) return STATUS_OBJECT_PATH_NOT_FOUND;
        dst = Join(npar, Leaf(nrel));
        std::string ex;
        if (d->ResolveLocked(nrel, &ex) && ex != src) {
            if (!replace) return STATUS_OBJECT_NAME_COLLISION;
            if (d->nodes[ex].e.d) return STATUS_ACCESS_DENIED;
            exists = ex;
        }
    }
    if (dst == src) return STATUS_SUCCESS;
    if (Hidden(dst)) return STATUS_OBJECT_NAME_INVALID;
    if (!exists.empty()) {   // 덮어쓰기 (예: 오피스가 임시 파일을 원래 이름으로 바꿀 때)
        Resp r = d->Via([&](Http& h) { return h.Req(L"DELETE", "/v1/file", {{"root", d->c.name}, {"path", exists}}); });
        if (!r.ok() && r.status != 404) return Impl_NetErr(r);
        d->Del(exists);
    }
    bool isNew; { std::lock_guard<std::mutex> g(fo->m); isNew = fo->isNew; }
    if (!isNew) {
        Resp r = d->Via([&](Http& h) { return h.Req(L"POST", "/v1/move", {{"root", d->c.name}, {"from", src}, {"to", dst}}, nullptr, 900); });
        if (!r.ok()) { d->Ev("이름 바꾸기 실패", src, r.error.empty() ? std::to_string(r.status) : r.error); return Impl_NetErr(r); }
    }
    d->MoveTree(src, dst);
    d->RekeyOpen(src, dst);
    d->Ev("↔ 이름 바꿈", src, "→ " + dst);
    return STATUS_SUCCESS;
}

static NTSTATUS GetSecurity(FSP_FILE_SYSTEM* fs, PVOID, PSECURITY_DESCRIPTOR sd, SIZE_T* pSd) {
    auto* d = I(fs);
    if (*pSd < d->sdLen) { *pSd = d->sdLen; return STATUS_BUFFER_OVERFLOW; }
    *pSd = d->sdLen;
    if (sd) memcpy(sd, d->sd, d->sdLen);
    return STATUS_SUCCESS;
}
static NTSTATUS SetSecurity(FSP_FILE_SYSTEM*, PVOID, SECURITY_INFORMATION, PSECURITY_DESCRIPTOR) { return STATUS_SUCCESS; }

static bool AddDir(WebDrive::Impl* d, PVOID* buf, const std::string& name, const Ent& e, NTSTATUS* res) {
    std::wstring w = W(name);
    if (w.size() > 255) return true;
    union { UINT8 B[FIELD_OFFSET(FSP_FSCTL_DIR_INFO, FileNameBuf) + 256 * sizeof(WCHAR)]; FSP_FSCTL_DIR_INFO D; } di;
    memset(&di.D, 0, sizeof(FSP_FSCTL_DIR_INFO));
    di.D.Size = (UINT16)(FIELD_OFFSET(FSP_FSCTL_DIR_INFO, FileNameBuf) + w.size() * sizeof(WCHAR));
    d->Fill(e, &di.D.FileInfo);
    memcpy(di.D.FileNameBuf, w.data(), w.size() * sizeof(WCHAR));
    return FspFileSystemFillDirectoryBuffer(buf, &di.D, res) != FALSE;
}

static NTSTATUS ReadDirectory(FSP_FILE_SYSTEM* fs, PVOID ctx, PWSTR, PWSTR marker, PVOID buf, ULONG len, PULONG pn) {
    auto* d = I(fs); auto* h = H(ctx);
    NTSTATUS res = STATUS_SUCCESS;
    if (d->lazy && marker == nullptr) { bool st; { std::shared_lock<std::shared_mutex> g(d->tmu); st = d->StaleLocked(h->fo->path); } if (st) d->LoadDir(h->fo->path); }
    if (FspFileSystemAcquireDirectoryBuffer(&h->dirBuf, marker == nullptr, &res)) {
        std::vector<std::pair<std::string, Ent>> list;
        Ent self; self.d = true;
        {
            std::shared_lock<std::shared_mutex> g(d->tmu);
            auto it = d->nodes.find(h->fo->path);
            if (it != d->nodes.end()) {
                self = it->second.e;
                for (auto& k : it->second.kids) { auto ci = d->nodes.find(Join(h->fo->path, k)); if (ci != d->nodes.end()) list.push_back({k, ci->second.e}); }
            }
        }
        bool ok = true;
        if (!h->fo->path.empty()) { ok = AddDir(d, &h->dirBuf, ".", self, &res) && AddDir(d, &h->dirBuf, "..", self, &res); }
        for (auto& [n, e] : list) { if (!ok) break; ok = AddDir(d, &h->dirBuf, n, e, &res); }
        FspFileSystemReleaseDirectoryBuffer(&h->dirBuf);
    }
    if (!NT_SUCCESS(res)) return res;
    FspFileSystemReadDirectoryBuffer(&h->dirBuf, marker, buf, len, pn);
    return STATUS_SUCCESS;
}

static NTSTATUS GetDirInfoByName(FSP_FILE_SYSTEM* fs, PVOID ctx, PWSTR fn, FSP_FSCTL_DIR_INFO* di) {
    auto* d = I(fs); auto fo = H(ctx)->fo;
    std::string want = U(fn ? fn : L""), hit;
    Ent e;
    if (d->lazy) { bool st; { std::shared_lock<std::shared_mutex> g(d->tmu); st = d->StaleLocked(fo->path); } if (st) d->LoadDir(fo->path); }
    {
        std::shared_lock<std::shared_mutex> g(d->tmu);
        auto it = d->nodes.find(fo->path);
        if (it == d->nodes.end()) return STATUS_OBJECT_NAME_NOT_FOUND;
        if (it->second.kids.count(want)) hit = want;
        else for (auto& k : it->second.kids) if (EqNoCase(k, want)) { hit = k; break; }
        if (hit.empty()) return STATUS_OBJECT_NAME_NOT_FOUND;
        e = d->nodes[Join(fo->path, hit)].e;
    }
    std::wstring w = W(hit);
    if (w.size() > 255) return STATUS_OBJECT_NAME_NOT_FOUND;
    di->Size = (UINT16)(FIELD_OFFSET(FSP_FSCTL_DIR_INFO, FileNameBuf) + w.size() * sizeof(WCHAR));
    d->Fill(e, &di->FileInfo);
    memcpy(di->FileNameBuf, w.data(), w.size() * sizeof(WCHAR));
    return STATUS_SUCCESS;
}

static FSP_FILE_SYSTEM_INTERFACE g_iface = [] {
    FSP_FILE_SYSTEM_INTERFACE f{};
    f.GetVolumeInfo = GetVolumeInfo;
    f.GetSecurityByName = GetSecurityByName;
    f.Create = Create;
    f.Open = Open;
    f.Overwrite = Overwrite;
    f.Cleanup = Cleanup;
    f.Close = Close;
    f.Read = Read;
    f.Write = Write;
    f.Flush = Flush;
    f.GetFileInfo = GetFileInfo;
    f.SetBasicInfo = SetBasicInfo;
    f.SetFileSize = SetFileSize;
    f.CanDelete = CanDelete;
    f.Rename = Rename;
    f.GetSecurity = GetSecurity;
    f.SetSecurity = SetSecurity;
    f.ReadDirectory = ReadDirectory;
    f.GetDirInfoByName = GetDirInfoByName;
    return f;
}();

bool WebDrive::Impl::Mount(std::string* err) {
    if (!LoadWinFsp()) { *err = "WinFsp 가 설치되어 있지 않음 — 설정 → 동기화 작업에서 [WinFsp 설치]"; return false; }
    std::wstring mp = c.mount;
    bool letter = mp.size() == 2 && mp[1] == L':';
    if (letter) {
        if (GetLogicalDrives() & (1u << (towupper(mp[0]) - L'A'))) { *err = U(mp) + " 드라이브 문자를 이미 다른 드라이브가 쓰고 있음"; return false; }
    } else {
        DWORD a = GetFileAttributesW(mp.c_str());
        if (a != INVALID_FILE_ATTRIBUTES) {   // WinFsp 는 없는 폴더에 붙음 → 빈 폴더면 지우고 붙임
            if (!(a & FILE_ATTRIBUTE_DIRECTORY) || !RemoveDirectoryW(mp.c_str())) { *err = U(mp) + " 폴더가 비어 있지 않음 (웹드라이브는 없거나 빈 폴더에 붙음)"; return false; }
        }
    }
    FSP_FSCTL_VOLUME_PARAMS vp{};
    vp.Version = sizeof vp;
    vp.SectorSize = 4096;
    vp.SectorsPerAllocationUnit = 1;
    vp.MaxComponentLength = 255;
    vp.VolumeCreationTime = Ft(NowNs());
    vp.VolumeSerialNumber = (UINT32)std::hash<std::string>{}(c.name);
    vp.FileInfoTimeout = 1000;
    vp.CaseSensitiveSearch = 0;
    vp.CasePreservedNames = 1;
    vp.UnicodeOnDisk = 1;
    vp.PersistentAcls = 1;
    vp.PostCleanupWhenModifiedOnly = 1;
    vp.FlushAndPurgeOnCleanup = 1;   // 닫으면 Windows 캐시를 비움 → 다른 PC가 고친 내용을 다음에 열 때 바로 봄
    vp.UmFileContextIsUserContext2 = 1;
    wcscpy_s(vp.FileSystemName, L"Mydrive");
    if (letter) {   // 드라이브 문자: 네트워크 드라이브로 (탐색기 '네트워크 위치'에 \\mydrive\이름 으로 보임)
        std::wstring share = Share();
        std::wstring pre = L"\\mydrive\\" + share;
        wcsncpy_s(vp.Prefix, pre.c_str(), _TRUNCATE);
        SetExplorerLabel(share);
        DriveIcon(true);
    }
    FSP_FILE_SYSTEM* f = nullptr;
    NTSTATUS s = FspFileSystemCreate((PWSTR)(letter ? L"" FSP_FSCTL_NET_DEVICE_NAME : L"" FSP_FSCTL_DISK_DEVICE_NAME), &vp, &g_iface, &f);
    if (!NT_SUCCESS(s)) { char b[64]; sprintf_s(b, "WinFsp 파일 시스템을 만들지 못함 (0x%08X)", (unsigned)s); *err = b; return false; }
    f->UserContext = this;
    s = FspFileSystemSetMountPoint(f, (PWSTR)mp.c_str());
    if (!NT_SUCCESS(s)) { FspFileSystemDelete(f); char b[64]; sprintf_s(b, "붙이지 못함 (0x%08X)", (unsigned)s); *err = b; return false; }
    s = FspFileSystemStartDispatcher(f, 0);
    if (!NT_SUCCESS(s)) { FspFileSystemDelete(f); char b[64]; sprintf_s(b, "시작하지 못함 (0x%08X)", (unsigned)s); *err = b; return false; }
    fs = f;
    return true;
}

// ---------- 바깥에서 쓰는 부분 ----------
WebDrive::WebDrive(WebDriveCfg c) : d_(std::make_unique<Impl>(std::move(c), this)) {}
WebDrive::~WebDrive() { Stop(); }
const WebDriveCfg& WebDrive::cfg() const { return d_->c; }
bool WebDrive::Mounted() const { return d_->mounted; }
bool WebDrive::Online() const { return d_->online; }
int WebDrive::Uploading() const { return d_->uploading; }
void WebDrive::Start() {
    d_->stop = false;
    d_->th = std::thread([this] { d_->Run(); });
}
void WebDrive::Stop() {
    if (d_->stop.exchange(true)) return;
    d_->poll.Abort();
    SetEvent(d_->wake);
    if (d_->th.joinable()) d_->th.join();
    d_->RcQuit();                // 구글 드라이브·원드라이브: rclone 에 끝내라고
    d_->Unmount();               // 열린 파일이 닫히며 남은 것은 올림 (Close → Release)
    d_->DriveIcon(false);
    d_->RetryPending();          // 그래도 못 올린 것 한 번 더
}

}   // namespace md
