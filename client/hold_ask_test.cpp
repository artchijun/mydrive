// 보류 [전부 지우기] 시험: 묶음 3개(폴더째 40개씩)를 PC에서 지우고, 파일이 계속 바뀌는 중에 모든 묶음을 지우기로 정함
//   → '수정이 몰릴 때 기다리기'(여기서는 20초)와 상관없이 바로 시작하고, 묶음 하나도 남지 않아야 함
// 사용: hold_ask_test.exe <토큰 파일> [서버 주소]   (서버의 test 폴더, 이 PC 의 C:\MydriveHoldTest 를 씀 — 끝나면 지움)
#include "engine.h"
#include "cloud.h"
#include <atomic>
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <string>
#include <thread>
using namespace md; namespace fs = std::filesystem;
static int bad = 0;
static void Check(const char* n, bool ok) { printf("%s %s\n", ok ? "  OK  " : "  FAIL", n); fflush(stdout); if (!ok) bad++; }
template <class F> static double Wait(F f, double sec) { auto t = GetTickCount64(); while (GetTickCount64() - t < sec * 1000) { if (f()) return (GetTickCount64() - t) / 1000.0; Sleep(50); } return -1; }
int wmain(int c, wchar_t** v) {
    SetConsoleOutputCP(65001);
    std::string tok; { std::ifstream f{fs::path(v[1])}; f >> tok; }
    fs::path L = L"C:\\MydriveHoldTest", S = L"C:\\MydriveHoldTest-state"; std::error_code ec; fs::remove_all(L, ec); fs::remove_all(S, ec); fs::create_directories(L); fs::create_directories(S);
    Config g; g.name = "test"; g.localRoot = L; g.serverUrl = c > 2 ? v[2] : L"http://192.168.0.6:8642"; g.token = tok; g.stateDir = S; g.massDeleteLimit = 50; g.quietSec = 20; g.maxDeferSec = 60; g.rescanMin = 10; g.pcName = L"HOLDTEST";
    fs::path T = L / L"보류시험"; const wchar_t* ds[] = {L"묶음1", L"묶음2", L"묶음3"};
    for (auto d : ds) { fs::create_directories(T / d / L"안"); for (int i = 0; i < 39; i++) std::ofstream(T / d / L"안" / (std::to_wstring(i) + L".txt")) << i; }
    std::atomic<bool> churn{false}, end{false};
    std::thread ch([&] { for (int i = 0; !end; i++) { if (churn) std::ofstream(L / L"계속바뀜.txt") << i; Sleep(3000); } });
    {
        Engine e(g); e.onEvent = [](const std::string& k, const std::string& p, const std::string& x) { if (k.find("올림") == std::string::npos && k.find("폴더") == std::string::npos) { printf("      %s  %s  %s\n", k.c_str(), p.c_str(), x.c_str()); fflush(stdout); } };
        e.Start();
        bool up = Wait([&] { return e.stats.up >= 117 && !e.busy; }, 60) >= 0; Check("처음 올리기", up);
        if (!up) { end = true; ch.join(); e.Stop(); cloud::Unregister(L"test"); return 1; }   // 서버에 못 붙음
        Sleep(3000);
        for (auto d : ds) fs::remove_all(T / d, ec);
        Check("삭제를 보류함", Wait([&] { return e.stats.heldDeletes > 50 && !e.busy; }, 120) >= 0);
        printf("      보류 %d개, 묶음 %zu곳\n", (int)e.stats.heldDeletes, e.HeldDirs(nullptr).size());
        churn = true; Sleep(8000);   // 수정이 몰리는 중 (기다리기에 들어감)
        int held = e.stats.heldDeletes; for (auto& d : e.HeldDirs(nullptr)) e.ConfirmDir(d.rel, d.lostOnPC);
        double t = Wait([&] { auto b = e.Batch(); return b.total > 0 && !b.active; }, 90);
        auto b = e.Batch(); printf("      끝나기까지 %.1f초 · %d/%d · 남은 보류 %d\n", t, b.done, b.total, (int)e.stats.heldDeletes);
        Check("기다리지 않고 바로 (10초 안)", t >= 0 && t < 10);
        Check("모든 묶음을 다 지움", b.total == held && b.done == held && Wait([&] { return e.stats.heldDeletes == 0; }, 5) >= 0);
        end = true; ch.join();   // 뒷정리: 시험 파일을 NAS 에서도 지움
        fs::remove_all(T, ec); fs::remove(L / L"계속바뀜.txt", ec); int64_t d0 = e.stats.delRemote;
        Sleep(1500); e.RunNow();
        Check("뒷정리", Wait([&] { return e.stats.delRemote >= d0 + 1; }, 60) >= 0);
        Sleep(2000); e.Stop();
    }
    cloud::Unregister(L"test"); fs::remove_all(L, ec); fs::remove_all(S, ec);
    printf("%s\n", bad ? "실패 있음" : "모두 통과"); return bad;
}
