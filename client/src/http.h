// http.h — NAS 서버(mydrived)와 주고받기 (WinHTTP)
#pragma once
#include "util.h"
#include <winhttp.h>
#include <map>
#include <vector>
#include <atomic>
#include <mutex>
#include <set>
#include <functional>

namespace md {

struct Resp {
    int status = 0;          // 0 = 연결 실패
    std::string body;        // JSON 등 (파일로 받을 때는 비어 있음)
    std::string error;       // 연결 실패 사유
    std::string entryHdr;    // X-Mydrive-Entry (내려받기: s:m:i)
    bool ok() const { return status >= 200 && status < 300; }
};

// 지금 이 스레드가 옮기는 파일 하나를 멈추라는 표시 (엔진이 올리기·받기 직전에 정하고 끝나면 비움)
extern thread_local const std::atomic<bool>* t_xferStop;

// 모든 연결에 함께 적용되는 속도 제한 (바이트/초, 0 = 제한 없음)
void SetRateLimit(int64_t upBps, int64_t downBps);
int64_t UpRateLimit();   // 올리기 제한 (0 = 없음) — 묶어 올리기는 제한이 없을 때만

class Http {
public:
    Http(const std::wstring& baseUrl, const std::string& token);
    ~Http();
    // q: 쿼리 (값은 UTF-8, 여기서 인코딩)
    Resp Req(const wchar_t* method, const std::string& path, const std::map<std::string, std::string>& q,
             const std::string* body = nullptr, int timeoutSec = 60);
    // 로컬 파일을 그대로 올림 (스트리밍). progress: 보낸 바이트
    Resp Upload(const std::string& path, const std::map<std::string, std::string>& q, const std::wstring& file,
                std::atomic<int64_t>* progress = nullptr);
    // 받아서 로컬 파일(임시)에 씀
    Resp Download(const std::string& path, const std::map<std::string, std::string>& q, const std::wstring& outFile,
                  std::atomic<int64_t>* progress = nullptr);
    // offset 부터 끝까지(end>=0 이면 end 직전까지) 받아 sink 로 넘김. sink 가 false 면 멈춤. r.entryHdr 에 파일 판
    Resp Stream(const std::string& path, const std::map<std::string, std::string>& q, int64_t offset,
                const std::function<bool(const char*, size_t)>& sink, std::atomic<int64_t>* progress = nullptr, int64_t end = -1);
    // 나눠 받기 (Prism 방식): todo 구간들을 연결 여러 개로 함께 받음.
    //   - 처음엔 구간을 연결 수만큼 고르게 나눔. todo[0] 의 첫 조각이 맨 먼저 (여는 프로그램이 읽는 자리)
    //   - 자기 조각을 끝낸 연결은 남은 가장 큰 조각의 뒤쪽 절반을 넘겨받음 (느린 연결 하나에 끝이 늘어지지 않게)
    //   - put(위치, 데이터, 길이): 여러 스레드에서 불림. 위치는 늘 4 KB 경계, 길이도 4 KB 배수 (파일 끝 조각만 예외)
    //   - 연결마다 받은 판(X-Mydrive-Entry)이 다르면(받는 사이 NAS 파일이 바뀜) 실패
    //   - done: 실제로 넘겨준 구간들 (끊겼을 때 이어 받기용)
    struct Span { int64_t a, b; };
    Resp MultiGet(const std::string& path, const std::map<std::string, std::string>& q, std::vector<Span> todo, int64_t total,
                  int maxConn, const std::function<bool(int64_t, const char*, size_t)>& put,
                  std::atomic<int64_t>* progress, const std::atomic<bool>* stop, std::vector<Span>* done = nullptr);
    // off 부터 len 바이트만 받아 out 에 (웹드라이브: 파일을 연 프로그램이 읽는 조각만)
    Resp Range(const std::string& path, const std::map<std::string, std::string>& q, int64_t off, int64_t len, std::string& out);
    std::atomic<bool> cancel{false};
    bool plain = false;   // true: 토큰·PC 이름 머리글을 붙이지 않음 (GitHub 등 바깥 서버)
    void Abort();
private:
    HINTERNET ses_ = nullptr, con_ = nullptr;
    std::mutex mu_;
    std::set<HINTERNET> live_;
    void Close(HINTERNET h);
    bool https_ = false;
    std::string token_;
    std::wstring basePath_;
    HINTERNET Open(const wchar_t* method, const std::string& path, const std::map<std::string, std::string>& q, int timeoutSec);
    static std::string Enc(const std::string& s);
    Resp Finish(HINTERNET h, HANDLE outFile, std::atomic<int64_t>* progress);
};

} // namespace md
