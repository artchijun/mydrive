// engine.h — 연결 하나(로컬 폴더 ↔ NAS 공유 폴더)의 양방향 동기화
//
// 세 가지 목록을 비교한다
//   local_  : 지금 PC 폴더의 상태
//   remote_ : 지금 NAS 의 상태 (서버의 변경 기록으로 늘 최신)
//   base_   : 마지막으로 양쪽이 같았을 때의 상태
// base 와 비교해 어느 쪽이 바뀌었는지 판단 → 바뀐 쪽을 다른 쪽에 옮긴다.
// 양쪽 다 바뀌면 지우거나 덮지 않고 둘 다 남긴다 (충돌 사본).
#pragma once
#include "util.h"
#include "http.h"
#include "cloud.h"
#include <map>
#include <set>
#include <unordered_map>
#include <vector>
#include <thread>
#include <atomic>
#include <functional>
#include <mutex>
#include <condition_variable>
#include <deque>
#include <memory>

namespace md {

struct LocalE  { bool d = false; int64_t s = 0, m = 0; uint64_t id = 0; uint32_t a = 0; uint8_t pin = 0; int64_t at = 0; };   // a: 파일 속성, pin: 0 없음 / 1 항상 유지 / 2 공간 확보 (위 폴더에서 물려받음 포함), at: 마지막으로 연 시각
struct RemoteE { bool d = false; int64_t s = 0, m = 0; uint64_t i = 0; };
struct BaseE   { bool d = false; int64_t ls = 0, lm = 0; uint64_t lid = 0; int64_t rs = 0, rm = 0; uint64_t ri = 0; };

struct Config {
    std::string name;            // 연결 이름 (서버의 root 이름과 같게)
    std::wstring localRoot;      // 예: C:\MydriveTest
    std::wstring serverUrl;      // 예: http://192.168.0.6:8642
    std::string token;
    std::wstring stateDir;       // 상태 파일 저장 위치
    int massDeleteLimit = 50;    // 한 번에 이만큼 넘게 지우면 멈추고 확인
    std::wstring pcName;         // 충돌 사본 이름에 넣을 PC 이름
    // 필터 (제외한 것은 양쪽 모두 건드리지 않음 — 지우지도 옮기지도 않음)
    std::vector<std::wstring> excludes;      // 이름 패턴: *.bak, node_modules, ~*  (경로의 어느 부분이든 맞으면 제외)
    int64_t maxFileSize = 0;                 // 이보다 큰 파일은 제외 (0 = 제한 없음)
    std::vector<std::string> skipDirs;       // 선택 동기화: 이 폴더(연결 안 경로)는 맞추지 않음
    std::vector<std::string> priorityDirs;   // 이 폴더 안 파일을 먼저 맞춤
    int rank = 0;                             // 폴더 짝 순서 (0 = 맨 위 = 가장 먼저). 위 짝이 옮기는 동안 아래 짝은 기다림
    int quietSec = 2;                        // 마지막 변경 뒤 이만큼 조용해지면 맞춤 (수정이 몰리면 미룸)
    int maxDeferSec = 30;                    // 그래도 이 시간이 지나면 맞춤
    int rescanMin = 5;                       // 알림이 없어도 이 간격으로 전체를 다시 확인
    bool onDemand = false;                   // 받는 방식: true = 필요할 때 받기 (새 파일은 자리만) / false = 모두 받아 두기. 탐색기 연동은 늘 켬
    std::vector<std::string> keepDirs;       // 항상 이 PC에 둘 폴더 (내용까지 늘 받아 둠) — 나머지는 요청 시 받기
    int autoFreeDays = 0;                    // 이만큼 안 연 파일은 온라인 전용으로 (0 = 끔)
    int everyHours = 0;                      // 언제 맞출지: 0 실시간(바뀌면 바로) · N 시간마다 · -1 원할 때만 ([지금 동기화]). 바뀐 것은 계속 알아 두고 때가 되면 맞춤
    int dailyAt = -1;                        // 0 이상이면 매일 이 시각(자정부터 분)에 맞춤 (everyHours 보다 먼저)
    int idlePcMin = 0;                       // 조건: 마우스·키보드 입력이 이만큼(분) 없을 때만 자동으로 맞춤 (0 = 따지지 않음)
    bool idleDisk = false;                   // 조건: 이 PC 폴더가 있는 드라이브가 한가할 때만 자동으로 맞춤
    int condMaxMin = 0;                      // 조건 때문에 이만큼(분) 넘게 기다렸으면 조건을 무시하고 맞춤 (0 = 끝없이 기다림)
};

struct Stats {
    std::atomic<int64_t> up{0}, down{0}, delLocal{0}, delRemote{0}, moved{0}, conflicts{0}, errors{0};
    std::atomic<int> heldDeletes{0};      // 확인을 기다리는 대량 삭제 개수
    std::atomic<int> pending{0};          // 이번에 할 일 남은 개수
    std::atomic<bool> online{false};
    std::atomic<int> waiting{0};          // 다른 프로그램이 쓰는 중이라 기다리는 파일 수
};

// 화면에 보여 줄 것: 지금 옮기는 파일 / 막힌 파일 / 파일을 잡고 있는 프로그램
struct Transfer { std::string p; bool up = false; int64_t total = 0, done = 0; uint64_t startTick = 0; };
struct StuckInfo { std::string p; std::string why; uint64_t since = 0; int fails = 0; bool locked = false; };
struct Holder { DWORD pid = 0; std::wstring name; FILETIME start{}; };
std::vector<Holder> FileHolders(std::wstring absPath);

// 탐색기 '동기화 상태 보기': 한 파일 또는 폴더 아래 전체가 NAS와 맞는지
struct ItemStatus {
    bool found = false, dir = false, excluded = false;
    int files = 0, dirs = 0, synced = 0, upWait = 0, downWait = 0, delWait = 0, both = 0, checkWait = 0;
    int onlineOnly = 0, transferring = 0, failing = 0, locked = 0, excludedN = 0;
    int64_t bytes = 0, localBytes = 0;
    std::vector<std::pair<std::string, std::string>> issues;   // (경로, 까닭) — 앞의 몇 개만
};

// 옮길 일 하나 (전송 통로에서 처리)
struct Job {
    enum Kind { Up, Down, Compare, Hydrate } kind;
    std::string p;
    LocalE l; RemoteE r;
    bool hasL = false;      // PC 에 이미 있음
    bool ph = false;        // 받지 않고 자리표시(온라인 전용)만 만들거나 고침
    bool hasBase = false; BaseE b;
    int64_t size = 0;
};

class Engine {
public:
    explicit Engine(Config c);
    ~Engine();
    bool RunPass();                       // 한 번 맞추기 (변경이 있었으면 true)
    void Start();                         // 감시하며 계속 맞추기 (스레드)
    void Stop();
    // [지우기]·[되살리기]는 누른 즉시: 정한 때·유휴 조건을 기다리지 않고 바로 한 번 돎 (runNow_)
    void ConfirmMassDelete() { confirmDelete_ = true; runNow_ = true; Kick(); }
    void RestoreMassDelete() { restoreDelete_ = true; runNow_ = true; Kick(); }
    // DSM 에서 다른 공유 폴더로 옮긴 것 알아채기: 보류된 'NAS에서 사라짐' 가운데 다른 연결의 NAS 에 같은 파일(이름·크기·수정 시각)이 생긴 것
    int HeldMoved(std::string* to) { std::lock_guard<std::mutex> g(cfMu_); if (to) *to = movedConn_; return movedN_; }
    void ConfirmMoved() { confirmMoved_ = true; runNow_ = true; Kick(); }   // [옮긴 것으로 처리]: 짝이 확인된 것만 옛 자리(PC)에서 지움 (휴지통)
    void WantKeyIndex() { rkWant_ = GetTickCount64() + 180000; Kick(); }   // 다른 연결이 'NAS 파일 찾기 색인'을 쓰겠다고 알림
    bool LookupKey(const std::string& k, std::string* rel) { std::lock_guard<std::mutex> g(rkMu_); auto it = rkIdx_.find(k); if (it == rkIdx_.end()) return false; if (rel) *rel = it->second; return true; }
    static std::string MoveKey(const std::string& leaf, int64_t size, int64_t mtimeNs) { return leaf + "|" + std::to_string(size) + "|" + std::to_string(mtimeNs / 1000000000LL); }   // 보류된 삭제를 하지 않고, 사라진 쪽에 다시 만듦
    void Kick() { SetEvent(wake_); }
    // [지금 동기화]: 'N시간마다'·'원할 때만' 작업도 지금 맞춤
    void RunNow() { runNow_ = true; SetEvent(wake_); }
    // '항상 유지'·'공간 확보'를 누름: 바로 한 번 돌고, 다 받을(비울) 때까지 상태 폴더에 적어 둠 → 앱을 다시 켜도 이어서 (정한 때를 기다리지 않음)
    //   abs 를 주면(오른쪽 클릭·Myplorer) 그 폴더의 '항상 유지' 받기를 동기화 차례와 따로 바로 시작 (긴 차례가 도는 중이어도 기다리지 않음)
    void PinAsked(const std::wstring& abs = L"", bool keep = true);
    // 시험용: rel 을 나눠 받기로 %TEMP%\mydrive-split-test.bin 에 받고 결과를 기록에 남김 (cut: 40% 에서 끊어 이어 받기 시험)
    void TestSplit(const std::string& rel, bool cut);
    int64_t LastPassMs() const { return lastPassMs_; }   // 'N시간마다'·'원할 때만': 마지막으로 맞추기 시작한 때 (1970년부터 ms, 0 = 아직)
    int64_t NextPassMs() const;   // 다음에 맞출 때 (1970년부터 ms, 0 = 정해진 때 없음: 실시간·원할 때만)
    // 조건(PC·드라이브 유휴)을 기다리는 중: 0 아님 · 1 PC 를 쓰는 중 · 2 드라이브가 바쁨
    int WaitingFor() const { return condWait_; }
    // NAS 전체 목록을 새로 받아 PC 가 들고 있는 목록을 바로잡음 ([NAS 다시 확인], 올리기가 'NAS에도 다른 판'으로 거절될 때)
    void ResyncRemote() { resync_ = true; scanAll_ = true; Kick(); }
    bool CancelTransfer(const std::string& p);   // 지금 옮기는 파일 하나를 멈추고, 그 판은 다시 옮기지 않음
    void ClearCanceled() { std::lock_guard<std::mutex> g(xMu_); canceled_.clear(); }   // [지금 동기화]: 취소한 것도 다시 맞춤
    // 일시 중지: minutes 동안 (0 = 다시 시작)
    // minutes > 0: 그만큼, < 0: 다시 시작할 때까지, 0: 다시 시작
    void Pause(int minutes) { pausedUntil_ = minutes > 0 ? GetTickCount64() + (uint64_t)minutes * 60000 : minutes < 0 ? (1ull << 62) : 0; Kick(); }
    bool PausedForever() const { return pausedUntil_ >= (1ull << 62); }
    void PauseMs(uint64_t ms) { pausedUntil_ = GetTickCount64() + ms; Kick(); }   // 앱을 다시 켰을 때 남은 멈춤 시간 이어 가기
    bool Paused() const { return pausedUntil_ > GetTickCount64(); }
    uint64_t PausedLeftMs() const { uint64_t t = pausedUntil_, n = GetTickCount64(); return t > n ? t - n : 0; }
    std::atomic<bool> busy{false};
    std::atomic<int> bigN{0};   // 큰 파일 통로에 줄 섰거나 옮기는 중인 수 (상태 표시용)
    const Config& cfg() const { return cfg_; }
    Stats stats;
    // 창에 보여 줄 활동 한 줄: 종류, 경로, 덧붙임 (다른 스레드에서 불림)
    std::function<void(const std::string& kind, const std::string& path, const std::string& extra)> onEvent;
    std::vector<Transfer> Transfers();      // 지금 옮기는 중 (진행률)
    std::vector<StuckInfo> StuckList();     // 다른 프로그램이 잡고 있거나 계속 실패하는 파일
    ItemStatus Status(const std::string& rel);   // rel: 연결 안 경로 ("" = 연결 전체)
    // 동기화 작업 사이 옮기기: 다른 연결이 'PC 파일 번호(lid)'로 물어봄 — 이 연결이 맞춰 둔 항목인데 지금 PC 의 그 자리에서 사라졌나
    bool OwnsMissing(uint64_t lid, std::string* p, BaseE* b);
    // '다른 동기화 작업으로 옮기기': NAS 에서 이미 다른 연결로 옮긴 항목 → PC 쪽 것을 휴지통으로 보내고 기록을 지움 (받지 않음)
    bool ForgetMoved(const std::string& rel);
    // 새로 생긴 충돌 사본 (이 PC 에서 만들었거나 다른 PC 가 만든 것을 받음) — 창이 가져가서 알림
    std::vector<std::string> TakeConflicts() { std::lock_guard<std::mutex> g(cfMu_); std::vector<std::string> v; v.swap(newConf_); return v; }
    // 보류된 대량 삭제 목록 파일 (메모장으로 엶)
    // 보류된 대량 삭제가 일어난 폴더 (많은 순, 상위 3곳). groups: 전체 곳 수
    // 보류된 삭제 묶음 (판단 근거 포함): 크기, 휴지통에 있는 수(=직접 지운 것)와 지운 때,
    // 다른 동기화 작업으로 옮겨진 것으로 보이는 수와 그 자리, 파일 이름 보기
    struct HeldDir {
        std::string rel; int n = 0; bool lostOnPC = false;
        int files = 0; int64_t bytes = 0;
        int inBin = 0; int64_t binAtMs = 0;           // Windows 휴지통에서 찾은 수, 가장 최근에 지운 때
        int moved = 0; std::string movedTo;           // 옮겨진 것으로 보이는 수, 가장 많이 간 "작업/폴더"
        int movedSure = 0;                            // 그중 확실한 것 (파일 번호·서버 기록·inode 로 찾음). 나머지는 이름·크기·시각만 같음
        std::map<std::string, int> movedTos;          // 간 자리마다 개수 (여러 곳으로 흩어졌을 수 있음)
        int movedOut = 0; std::string movedOutTo;     // 동기화 밖 다른 자리로 옮김 (PC: 파일 번호로 찾음 / NAS: inode 로 찾음)
        int byPc = 0; std::string pcName, pcAct; int64_t pcAtMs = 0;   // NAS에서 사라짐: Mydrive 를 쓰는 다른 기기가 지우거나 옮김 (서버 기록)
        int nasBin = 0; int64_t nasBinAtMs = 0;       // NAS에서 사라짐: 공유 폴더 #recycle 에 있음 (DSM·SMB 로 직접 지움)
        std::vector<std::string> samples;             // 파일 이름 몇 개
        int64_t movedBytes = 0;                       // 그중 옮겨진 것의 크기 (원인 모름 묶음 안의 옮긴 것을 따로 셈)
    };
    // 보류된 파일 하나 (화면에서 파일마다 고르기). why: 'b' 휴지통 'm' 옮김(다른 작업) 'o' 동기화 밖으로 옮김 'p' 다른 기기 'r' NAS #recycle 'u' 모름
    struct HeldItem { std::string p, grp; bool lostOnPC = false; int64_t size = 0, mtime = 0; char why = 'u'; std::string to; bool sure = false; };   // to: 같은 파일이 있는 자리
    std::vector<HeldItem> HeldItems(const std::string& grp, bool lostOnPC) {
        std::lock_guard<std::mutex> g(cfMu_); std::vector<HeldItem> v;
        for (auto& h : heldItems_) if (h.lostOnPC == lostOnPC && h.grp == grp) v.push_back(h);
        return v;
    }
    // 파일 하나씩 정하기 (묶음 선택의 예외): 지우기 / 되살리기 (되살리면 사라진 위 폴더도 함께)
    void ConfirmPaths(const std::vector<std::pair<std::string, bool>>& v) { { std::lock_guard<std::mutex> g(cfMu_); pathConfirm_.insert(pathConfirm_.end(), v.begin(), v.end()); } heldAsk_ = true; runNow_ = true; Kick(); }
    void RestorePaths(const std::vector<std::pair<std::string, bool>>& v) { { std::lock_guard<std::mutex> g(cfMu_); pathRestore_.insert(pathRestore_.end(), v.begin(), v.end()); } heldAsk_ = true; runNow_ = true; Kick(); }
    // 묶음 하나만 정하기: 그 폴더(rel)의 'PC에서 사라짐'(lostOnPC) 또는 'NAS에서 사라짐' 항목만 지우거나 되살림
    // 보류를 [지우기]·[되살리기]로 정한 뒤의 진행 (팝업이 진행 막대·결과 카드로 보여 줌)
    struct BatchInfo { bool active = false, del = true, onPC = false; int total = 0, done = 0, stuck = 0; int64_t bytes = 0; uint64_t start = 0, end = 0; };
    BatchInfo Batch() { std::lock_guard<std::mutex> g(cfMu_); return batch_; }
    void BatchSeen() { std::lock_guard<std::mutex> g(cfMu_); if (!batch_.active) batch_ = BatchInfo{}; }   // 결과 카드를 닫음
private:
    void BatchAdd(const std::string& p, bool del, bool onPC);   // 결정할 때 (cfMu_ 밖)
    void BatchTick(const std::string& p);                      // 하나 지웠을 때
    bool BatchOpen();                                          // 정한 것을 아직 다 못 끝냄 (줄지 않고 막힌 것은 아님)
public:
    void ConfirmDir(const std::string& rel, bool lostOnPC) { { std::lock_guard<std::mutex> g(cfMu_); grpConfirm_.push_back({rel, lostOnPC}); } heldAsk_ = true; runNow_ = true; Kick(); }
    void RestoreDir(const std::string& rel, bool lostOnPC) { { std::lock_guard<std::mutex> g(cfMu_); grpRestore_.push_back({rel, lostOnPC}); } heldAsk_ = true; runNow_ = true; Kick(); }
    int64_t HeldSinceMs() { std::lock_guard<std::mutex> g(cfMu_); return heldSince_; }   // 처음 알아챈 때
    std::vector<HeldDir> HeldDirs(int* groups) { std::lock_guard<std::mutex> g(cfMu_); if (groups) *groups = heldGroups_; return heldDirs_; }
    std::wstring HeldFile() const { return cfg_.stateDir + L"\\" + W(cfg_.name) + L" 삭제 보류 목록.txt"; }
private:
    // 동기화 작업 사이 옮기기 (engine.cpp '동기화 작업 사이 옮기기' 참고)
    std::mutex idxMu_;
    std::unordered_map<uint64_t, std::pair<std::string, BaseE>> lidIdx_;   // base 의 PC 파일 번호 → (경로, 마지막 상태). Save 때 다시 만듦
    void RebuildIdx();
    std::map<std::string, uint64_t> xAdopt_;    // 다른 작업에서 NAS 안에서 옮겨 온 폴더 → 이 시각까지 아래 항목은 NAS 목록이 따라오면 그대로 맞춤
    std::map<std::string, uint64_t> xOutWait_;  // 다른 작업으로 옮겨 간 항목 → 처음 본 시각 (그쪽이 NAS 안에서 옮길 때까지 지우지 않음, 최대 1분)
    bool CrossMoveIn(const std::string& p, const LocalE& l);   // 받는 쪽: 다른 작업에서 옮겨 왔으면 NAS 안에서 옮기고 true
    bool MovedElsewhere(uint64_t lid);          // 보내는 쪽: 이 파일 번호가 지금 다른 작업 폴더 안에 있나
    Config cfg_;
    Http http_, poll_, fetch_;   // fetch_: 탐색기에서 온라인 전용 파일을 열 때
    // 탐색기 연동 (Cloud Files)
    bool cloudOn_ = false;       // 자리표시·상태 아이콘을 다룸
    bool unregister_ = false;    // 연동을 끄는 중: 온라인 전용 파일을 모두 받은 뒤 등록을 풂
    uint8_t rootPin_ = 0;
    cloud::Connection cc_;
    std::mutex spMu_;
    struct SyncRetry { uint64_t next = 0; int fails = 0; bool link = false; };
    std::map<std::string, SyncRetry> syncPending_;   // '맞춤' 표시를 못 한 항목 (쓰는 중 · 읽기 전용 · 하드링크) — next 때가 지나면 다시, 거듭 안 되면 간격을 늘림
    size_t syncNoted_ = 0;                           // 마지막으로 기록에 남긴 못 붙인 개수
    std::set<std::string> keepApplied_;   // '항상 둘 폴더'로 표시해 둔 폴더 (설정에서 빠지면 표시를 풂)
    bool keepLoaded_ = false;
    // 마지막으로 열어서(받아서) 쓴 시각 — Windows 가 '마지막 접근 시각'을 안 남기는 PC 가 많아서 직접 기록
    std::mutex openMu_;
    std::map<std::string, int64_t> opened_;
    bool openedDirty_ = false;
    void NoteOpened(const std::string& p);
    int64_t OpenedAt(const std::string& p);
    void SaveOpened();
    void LoadOpened();
    uint64_t lastAutoFree_ = 0;
    void ApplyKeepDirs();
    void CloudStart();
    void CloudStop();
    bool InSync(const std::string& p, bool d);
    bool Placeholder(const Job& j);
    bool CloudFetch(const std::wstring& abs, int64_t off, int64_t total, const std::function<bool(int64_t, const char*, size_t)>& put);
    uint8_t ParentPin(const std::string& p) const;
    std::map<std::string, LocalE> local_;
    std::vector<std::string> exclPlain_;
    std::vector<std::string> exclTree_;    // 늘 빼는 이름의 보통 폴더·파일 (예: 예전 시놀로지 드라이브가 남긴 .SynologyWorkingDirectory) — 안까지 '이 PC에만'으로 표시   // 이번에 훑으며 본, 체크로 뺀 보통 파일 (탐색기 표시만 고침)
    std::map<std::string, RemoteE> remote_;
    std::map<std::string, BaseE> base_;
    std::string epoch_;
    int64_t seq_ = 0;
    std::atomic<int64_t> polledSeq_{0};
    std::atomic<bool> stop_{false}, confirmDelete_{false}, restoreDelete_{false};
    std::atomic<uint64_t> pausedUntil_{0};
    std::atomic<bool> runNow_{false};
    std::atomic<int64_t> lastPassMs_{0};
    bool chain_ = false;           // 'N시간마다'·'원할 때만': 맞추기 차례가 이어지는 중 (바뀐 게 있어 한 번 더)
    uint64_t lastPing_ = 0;
    std::atomic<int> condWait_{0};
    uint64_t condAt_ = 0; int condLast_ = 0;
    uint64_t condSince_ = 0;                 // 조건 때문에 기다리기 시작한 때 (0 = 기다리지 않음)
    int CondNow();                 // 조건 확인: 0 맞음 · 1 PC 사용 중 · 2 드라이브 바쁨 (20초 동안 기억)
    bool WaitTurn();               // 'N시간마다'·'원할 때만': 때가 아니면 기다리고 false
    HANDLE wake_ = nullptr;
    // 상태(local_/remote_/base_)를 여러 통로가 함께 쓰므로 잠금
    std::recursive_mutex mu_;
    // 큰 파일 통로: 맞추기 차례와 상관없이 뒤에서 옮김 → 작은 파일이 큰 파일 뒤에 줄 서지 않음
    std::set<std::string> inflight_;
    std::deque<Job> bigQ_;
    std::mutex qMu_;
    std::condition_variable qCv_;
    std::vector<std::thread> bigWorkers_;
    void BigWorker();
    bool RunJob(const Job& j);
    std::thread loop_, pollThread_, watchThread_;
    // '항상 유지'·'공간 확보' 바로 처리: 동기화 차례와 따로 도는 통로 (폴더를 받아 그 안을 8개씩 함께 받거나 비움)
    std::thread pinThread_;
    std::mutex pinMu_;
    std::condition_variable pinCv_;
    std::deque<std::pair<std::wstring, bool>> pinQ_;   // (폴더·파일, 항상 유지=true / 공간 확보=false)
    void PinMain();
    HANDLE watchDir_ = INVALID_HANDLE_VALUE;
    bool dirty_ = false; uint64_t lastSave_ = 0, rkAt_ = 0, prof_[4] = {};   // prof_: 한 번 맞추기 단계별 걸린 시간(ms)
    int lastHeld_ = -1; uint64_t heldInfoAt_ = 0;   // 보류 판단 근거를 마지막으로 계산한 때 (1분마다 다시)
    std::atomic<bool> resync_{false};
    uint64_t lastResync_ = 0;
    std::mutex cfMu_;
    std::atomic<bool> heldAsk_{false};   // 보류를 [지우기]·[되살리기]로 정함 → 하던 차례를 바로 끊고 새 차례에서 처리 (긴 받기 뒤에 줄 서지 않게)
    BatchInfo batch_; std::set<std::string> batchPaths_; int batchStall_ = 0, batchLast_ = -1;   // 정한 묶음의 진행
    std::vector<std::string> newConf_;
    std::vector<HeldDir> heldDirs_; int heldGroups_ = 0; int64_t heldSince_ = 0;
    // 옮겨진 것 알아채기 (위 HeldMoved). movedTo_/movedN_/movedConn_ 은 cfMu_ 로 보호
    std::map<std::string, std::pair<std::string, std::string>> movedTo_;   // 이 연결 경로 → (옮겨 간 연결, 그 연결 안 경로). 폴더는 연결 이름이 빈 값
    int movedN_ = 0; std::string movedConn_; uint64_t movedAt_ = 0;
    std::atomic<bool> confirmMoved_{false};
    std::set<std::string> allowDel_;   // [옮긴 것으로 처리]로 보류를 푼 항목 (mu_ 로 보호)
    std::set<std::string> allowDelR_;  // 묶음별 [지우기]로 보류를 푼 'PC에서 사라짐' 항목 (NAS 에서도 지움)
    std::vector<std::pair<std::string, bool>> grpConfirm_, grpRestore_, pathConfirm_, pathRestore_;
    std::vector<HeldItem> heldItems_;   // 보류된 파일 (묶음 rel·방향과 함께, cfMu_)   // 묶음별 [지우기]·[되살리기] 요청 (cfMu_)
    bool stickyL_ = false, stickyR_ = false;   // 한 번 보류되면 그 방향은 모두 정할 때까지 계속 보류 (일부를 되살려 한도 아래로 내려가도 나머지가 저절로 지워지지 않게)
    struct Why { char k = 0; std::string pc, act, to; int64_t t = 0; };   // NAS에서 사라진 까닭 (서버 /v1/whydel): 'p' 다른 기기 'm' 옮김 'r' #recycle 'u' 모름
    std::map<std::string, Why> why_;
    // 다른 연결이 찾아볼 NAS 파일 색인: MoveKey → 경로 (rkMu_ 만 잡음, g_engMu 를 잡은 채로도 됨)
    std::atomic<uint64_t> rkWant_{0}; std::mutex rkMu_; std::unordered_map<std::string, std::string> rkIdx_; int64_t rkSeq_ = -1;
    void NoteConflict(const std::string& p) { std::lock_guard<std::mutex> g(cfMu_); if (newConf_.size() < 500) newConf_.push_back(p); }
    int rootSync_ = 0;   // 맨 위 폴더에 알린 상태: 0 아직, 1 맞춰짐, 2 맞추는 중
    std::map<std::string, std::pair<std::string, uint64_t>> waitNote_;   // 기다리는 파일 → (알린 내용, 처음 본 시각) — xMu_ 로 보호
    struct XState { bool up; int64_t total; std::atomic<int64_t> done{0}; uint64_t start; std::atomic<bool> cancel{false}, gone{false}; int64_t sigS = -1, sigM = 0; };   // gone: 올리는 중에 PC에서 지움
    struct Canceled { bool up; int64_t s, m; };   // 취소한 파일: 그 판(크기·시각)이 그대로인 동안은 다시 옮기지 않음
    std::map<std::string, Canceled> canceled_;   // xMu_ 로 보호
    struct FailInfo { int n = 0; uint64_t first = 0, last = 0; std::string msg; };
    std::mutex xMu_;
    std::map<std::string, std::shared_ptr<XState>> xfers_;
    std::map<std::string, FailInfo> fails_;
    std::atomic<uint64_t> failRetryAt_{0};
    std::shared_ptr<XState> BeginXfer(const std::string& p, bool up, int64_t total, int64_t sigS = -1, int64_t sigM = 0);
    void EndXfer(const std::string& p);
    uint64_t retryAt_ = 0;                          // 기다리는 파일을 다시 볼 시각
    bool Excluded(const std::string& p, bool d, int64_t size) const;
    bool Busy(const std::string& p, bool forDownload);   // 다른 프로그램이 쓰는 중이면 알리고 true
    std::set<std::string> warned_;

    bool PassOnce();
    bool RefreshRemote();
    bool ScanLocal();
    bool ListDir(const std::string& dir, uint8_t parentPin, int64_t nowNs, std::vector<std::pair<std::string, LocalE>>& out, std::vector<std::string>& exclPlain);
    bool ScanTree(const std::string& start, uint8_t startPin, int64_t nowNs, std::map<std::string, LocalE>& out, std::vector<std::string>& exclPlain);
    // 바뀐 폴더만 훑기: 폴더 감시(WatchMain)가 바뀐 폴더를 모아 두고, ScanLocal 이 그 폴더만 다시 읽음
    std::mutex ddMu_; std::set<std::string> dirtyDirs_;
    std::atomic<bool> scanAll_{true}, watchOk_{false};   // scanAll_: 다음에는 전체를 읽음 · watchOk_: 폴더 감시가 돌고 있음
    bool haveLocal_ = false; uint64_t lastFull_ = 0; int scanDirs_ = -1;
    bool checkedOnce_ = false; uint64_t lastFullCheck_ = 0; int fastN_ = 0;   // 비교의 빠른 길: 한 번 전부 검사했나 · 마지막 전부 검사 시각 · 이번에 빠른 길로 간 수   // scanDirs_: 이번에 읽은 폴더 수 (-1 = 전체)
    std::vector<char> scanBuf_;
    void ApplyRemoteEntry(const std::string& p, const RemoteE& e);
    bool DetectRenames();
    // 실행
    bool Upload(const std::string& p, const LocalE& l, const BaseE* b);
    // 올린 뒤 결과 처리 (한 파일·묶음 공통). marks 를 주면 탐색기 '맞춰짐' 표시는 잠금 밖에서 하도록 모아 둠
    bool UploadDone(const std::string& p, const LocalE& l, const Resp& r, std::vector<std::pair<std::string, bool>>* marks);
    // 작은 파일 여러 개를 한 요청으로 (서버 /v1/batch). 서버가 모르면 false → 하나씩 올림
    int UploadBatch(const std::vector<const Job*>& jobs, bool& fallback);
    std::atomic<bool> batchOk_{true};   // 서버가 묶음 올리기를 지원하는지 (404 면 끔)
    bool Download(const std::string& p, const RemoteE& r, const BaseE* b);
    bool MkdirRemote(const std::string& p);
    bool MkdirLocal(const std::string& p, const RemoteE& r);
    bool DeleteRemote(const std::string& p, const BaseE& b);
    bool DeleteLocal(const std::string& p);
    bool KeepBothLocal(const std::string& p);   // 로컬 판을 충돌 사본 이름으로 바꿔 둠
    void HealInSync();                          // 켠 뒤 한 번: 맞춰진 항목인데 '맞춰짐' 표시가 빠진 것에 다시 붙임
    bool healed_ = false;
    int BrokenLocal(const std::string& p, int64_t size);   // PC 판 끝부분이 0 으로만 차 있고 NAS 판은 아님 (덜 받은 채 크기만 맞춰진 깨진 파일): 1 깨짐, 0 아님, -1 확인 못 함
    int SameContent(const std::string& p);      // 크기·시각이 같아도 내용(SHA-256)까지 같은지: 1 같음, 0 다름, -1 확인 못 함
    bool StatLocal(const std::string& p, LocalE& out);
    void SetBase(const std::string& p, const LocalE& l, const RemoteE& r, bool mark = true);   // mark=false: '맞춰짐' 표시는 부른 쪽이 잠금 밖에서
    void Rekey(const std::string& from, const std::string& to);   // 폴더째 이름이 바뀐 경우 아래 항목까지
    void Load();
    void Save();
    void Event(const char* kind, const std::string& p, const std::string& extra = "");
    void LoopMain();
    void PollMain();
    void WatchMain();
    void WatchOnce(bool again);
};

} // namespace md
