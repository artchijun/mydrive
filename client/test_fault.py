# 사고 상황 시험 — 끊김·엉뚱한 응답·빈 목록. 진짜 NAS 를 쓰지 않고 이 PC 안의 가짜 서버로만 함
#   실행: python client\test_fault.py [mydrive-cli.exe]
import http.server, json, os, shutil, subprocess, sys, tempfile, threading, time, urllib.parse
HERE = os.path.dirname(os.path.abspath(__file__))
CLI = sys.argv[1] if len(sys.argv) > 1 else os.path.join(HERE, "build", "mydrive-cli.exe")
T = tempfile.mkdtemp(prefix="mydrive_fault_"); L = os.path.join(T, "pc"); ST = os.path.join(T, "state")
ok = fail = 0
def check(n, c, info=""):
    global ok, fail
    if c: ok += 1; print("  통과 ", n, flush=True)
    else: fail += 1; print("  실패 ", n, str(info)[-500:], flush=True)

class S:   # 가짜 NAS
    files = {}; log = []; seq = 0; ino = 100; epoch = "e1"; mode = ""
    @classmethod
    def put(c, p, data, m=None, d=False):
        c.seq += 1; old = c.files.get(p); i = old["i"] if old else c.ino; c.ino += 1
        c.files[p] = {"p": p, "d": d, "s": len(data), "m": m or time.time_ns() // 100 * 100, "i": i, "data": data}; c.log.append((c.seq, "put", c.ent(p))); return c.ent(p)
    @classmethod
    def ent(c, p): return {k: v for k, v in c.files[p].items() if k != "data"}
    @classmethod
    def rm(c, p):
        for q in [q for q in c.files if q == p or q.startswith(p + "/")]: c.seq += 1; c.log.append((c.seq, "del", {"p": q, "s": 0, "m": 0, "i": 0})); del c.files[q]

class Hd(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *a): pass
    def out(self, b, code=200, h={}):
        if not isinstance(b, bytes): b = json.dumps(b).encode()
        self.send_response(code); [self.send_header(k, v) for k, v in h.items()]; self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def go(self):
        u = urllib.parse.urlparse(self.path); q = dict(urllib.parse.parse_qsl(u.query)); p = q.get("path"); M = self.command
        n = int(self.headers.get("Content-Length") or 0); body = self.rfile.read(n) if n else b""
        if u.path == "/v1/ping": return self.out(b"mydrived 0.6.23")
        if u.path == "/v1/changes":
            if S.mode == "html-changes": return self.out(b"<html>login</html>")
            if S.mode == "list-changes": return self.out([1, 2])
            if q["epoch"] != S.epoch: return self.out({"reset": True})
            return self.out({"seq": S.seq, "changes": [{"q": a, "op": o, "e": e} for a, o, e in S.log if a > int(q["since"])]})
        if u.path == "/v1/snapshot":
            if S.mode == "odd-snapshot": return self.out({"ok": True})
            return self.out({"epoch": S.epoch, "seq": S.seq, "entries": [S.ent(p) for p in S.files]})
        if u.path == "/v1/move":
            a, b = q["from"], q["to"]
            for x in [x for x in S.files if x == a or x.startswith(a + "/")]:
                f = S.files.pop(x); y = b + x[len(a):]; f["p"] = y; S.files[y] = f; S.seq += 1; S.log.append((S.seq, "del", {"p": x, "s": 0, "m": 0, "i": 0})); S.seq += 1; S.log.append((S.seq, "put", S.ent(y)))
            return self.out(S.ent(b))
        if u.path == "/v1/mkdir": return self.out(b"<html>login</html>" if S.mode == "html-put" else S.put(p, b"", d=True))
        if u.path == "/v1/file" and M == "GET":
            f = S.files[p]; d = f["data"]; h = {"X-Mydrive-Entry": "%d:%d:%d" % (f["s"], f["m"], f["i"])}
            if S.mode == "cut":
                self.send_response(200); [self.send_header(k, v) for k, v in h.items()]; self.send_header("Content-Length", str(len(d))); self.end_headers()
                self.wfile.write(d[:len(d) * 2 // 5]); self.wfile.flush(); self.close_connection = True; return
            return self.out(d, 200, h)
        if u.path == "/v1/file" and M == "PUT":
            if S.mode == "html-put": return self.out(b"<html>login</html>")
            if S.mode == "short-put": body = b""
            return self.out(S.put(p, body, int(q["mtime"])))
        if u.path == "/v1/file" and M == "DELETE": S.rm(p); return self.out({"ok": True})
        self.out({"err": "none"}, 404)
    do_GET = do_PUT = do_POST = do_DELETE = go

srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Hd); threading.Thread(target=srv.serve_forever, daemon=True).start()
def run(mode="", **env):
    S.mode = mode
    r = subprocess.run([CLI, "--server", "http://127.0.0.1:%d" % srv.server_port, "--token", "t", "--root", "fault", "--local", L, "--state", ST, "--pc", "PC1", "--once"],
                       capture_output=True, text=True, encoding="utf-8", errors="replace", env={**os.environ, **env}, timeout=120)
    S.mode = ""; res = {"rc": r.returncode, "out": r.stdout}
    for l in r.stdout.splitlines():
        if l.startswith("RESULT"): res.update((k, int(v)) for k, v in (x.split("=") for x in l.split()[1:]))
    return res
def new():
    S.files.clear(); S.log.clear(); S.seq = 0; S.epoch = "e%d" % time.time_ns()
    for d in (L, ST): shutil.rmtree(d, ignore_errors=True); os.makedirs(d)
def w(n, b): p = os.path.join(L, n); os.makedirs(os.path.dirname(p), exist_ok=True); open(p, "wb").write(b); os.utime(p, (time.time() - 60,) * 2)
def rd(n):
    try: return open(os.path.join(L, n), "rb").read()
    except OSError: return None
def names(): return sorted(os.listdir(L))

try:
    A = os.urandom(300000)
    new(); S.put("a.bin", A); w("b.txt", b"hello"); r = run()
    check("보통: 받기·올리기", rd("a.bin") == A and S.files.get("b.txt", {}).get("data") == b"hello", r)
    r = run(); check("보통: 두 번째에는 할 일 없음", r.get("up") == 0 and r.get("down") == 0 and r.get("errors") == 0, r)
    w("b.txt", b"hello again"); S.put("a.bin", A[::-1]); r = run(); check("보통: 양쪽 고친 것", rd("a.bin") == A[::-1] and S.files["b.txt"]["data"] == b"hello again", r)

    new(); [w("many/n%02d.txt" % i, b"%d" % i) for i in range(45)]; w("ren.txt", b"rename me"); w("dir/x.txt", b"x"); w("both.txt", b"base"); S.put("nas", b"", d=True); S.put("nas/y.txt", b"y"); run()
    check("보통: 작은 파일 여럿과 폴더", len(S.files) == 53 - 1 and rd("nas/y.txt") == b"y", (len(S.files), sorted(S.files)[:8]))
    os.rename(os.path.join(L, "ren.txt"), os.path.join(L, "renamed.txt")); r = run(); check("보통: 이름만 바꿈", r.get("moved") == 1 and r.get("up") == 0 and "renamed.txt" in S.files and "ren.txt" not in S.files, r)
    shutil.rmtree(os.path.join(L, "dir")); S.rm("nas"); r = run(); check("보통: 폴더 지우기 양쪽", "dir" not in S.files and "dir/x.txt" not in S.files and rd("nas/y.txt") is None and r.get("held") == 0, r)
    w("both.txt", b"PC version"); S.put("both.txt", b"NAS side"); r = run(); c = [n for n in names() if "충돌" in n]
    check("보통: 양쪽에서 고치면 둘 다 남김", rd("both.txt") == b"NAS side" and len(c) == 1 and rd(c[0]) == b"PC version" and c[0] in S.files, (r, names()))
    r = run(); check("보통: 그 뒤 할 일 없음", r.get("up") == 0 and r.get("down") == 0 and r.get("errors") == 0 and r.get("conflicts") == 0, r)

    new(); S.put("a.bin", A); r = run("cut")
    check("받다가 끊기면 받은 것으로 치지 않음", rd("a.bin") is None and r.get("down") == 0, (r, names()))
    check("끊긴 임시 파일을 남기지 않음", not [n for n in names() if n.startswith(".mydrive-tmp")], names())
    r = run(); check("다시 연결되면 온전히 받음", rd("a.bin") == A, r)
    S.put("a.bin", A + b"x"); r = run("cut"); check("고친 판을 받다 끊기면 옛 파일이 그대로", rd("a.bin") == A, r)

    new(); w("u.txt", b"upload me"); w("sub/v.txt", b"in folder"); r = run("html-put")
    check("올리기에 엉뚱한 응답: 앱이 꺼지지 않음", "up" in r and r["up"] == 0, r)
    r = run(); check("그다음에 제대로 올림", S.files.get("u.txt", {}).get("data") == b"upload me" and S.files.get("sub/v.txt", {}).get("data") == b"in folder", r)
    for m in ("html-changes", "list-changes"): r = run(m); check("목록에 엉뚱한 응답(%s): 꺼지지 않고 그대로 둠" % m, "up" in r and rd("u.txt") == b"upload me", r)
    S.epoch = "other1"; r = run("odd-snapshot"); check("목록 없는 응답: 아무것도 지우지 않음", "delL" in r and r["delL"] == 0 and rd("u.txt") == b"upload me", r)

    new(); w("e.txt", b"not empty"); r = run("short-put"); r = run()
    check("NAS에 빈 채로 들어가면 다시 올림", S.files["e.txt"]["data"] == b"not empty", r)

    new(); [w("f%d.txt" % i, b"x%d" % i) for i in range(6)]; run(); keep = dict(S.files); S.files.clear(); S.log.clear(); S.epoch = "empty"; r = run()
    check("NAS 목록이 통째로 비면 묻기 전에는 PC에서 지우지 않음", r.get("delL") == 0 and r.get("held") == 6 and len(names()) == 6, r)
    S.files.update(keep); S.epoch = "back"; r = run(); check("NAS가 돌아오면 그대로 이어짐", len(names()) == 6 and len(S.files) == 6 and r.get("held") == 0, r)
    for n in names(): os.remove(os.path.join(L, n))
    r = run(); check("PC 폴더가 통째로 비면 묻기 전에는 NAS에서 지우지 않음", r.get("delR") == 0 and r.get("held") == 6 and len(S.files) == 6, r)

    new(); w("big.bin", os.urandom(2 << 20)); w("s.txt", b"s"); w("k.txt", b"k"); run(); S.rm("big.bin"); r = run(MYDRIVE_BIN_MAX_MB="1")
    check("휴지통보다 큰 파일은 지우지 않고 알림", rd("big.bin") is not None and r.get("errors", 0) > 0, r)
    S.rm("s.txt"); r = run(MYDRIVE_BIN_MAX_MB="1"); check("작은 파일은 평소대로 휴지통으로", rd("s.txt") is None and rd("k.txt") == b"k", r)

    old = os.environ.get("MYDRIVE_OLD_CLI")      # 예전 판이 남긴 잘못된 기록 바로잡기
    if old:
        cur = CLI; new(); S.put("t.bin", A); w("e.txt", b"content"); CLI = old; run("cut"); cut = rd("t.bin"); print("        예전 판: 잘린 채 받아 둔 크기", cut and len(cut)); run("short-put"); CLI = cur
        r = run(); r = run(); conf = [n for n in names() if "충돌" in n]
        check("예전 판이 잘라 받은 파일을 온전히 되찾음", cut and len(cut) < len(A) and rd("t.bin") == A and S.files["t.bin"]["data"] == A, (r, names()))
        check("예전 판이 비워 올린 파일을 다시 올림", S.files["e.txt"]["data"] == b"content", r)
finally:
    shutil.rmtree(T, ignore_errors=True)
print("통과 %d, 실패 %d" % (ok, fail)); sys.exit(1 if fail else 0)
