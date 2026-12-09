// why.go — 대량 삭제 보류의 원인 알아내기: PC 앱이 "NAS에서 사라진" 항목을 보내면 왜 사라졌는지 알려 줌
//
//	POST /v1/whydel?root=R   본문: [{"p":"경로","i":inode}, ...] (최대 20000개)
//	답: [{"p":..,"why":"pc|moved|recycle|unknown","act":..,"pc":..,"t":ns,"to":..}, ...]
//
//	pc      — Mydrive 를 쓰는 다른 기기가 지우거나 옮김 (동기화 기록 activity.go: 어느 PC·언제·어디로)
//	moved   — 같은 파일(inode)이 NAS 의 다른 자리에 있음 (DSM·File Station·SMB 로 옮김) → to = "연결: 경로"
//	recycle — 공유 폴더의 #recycle 에 있음 (DSM·File Station·SMB 로 지움) → t = 휴지통에 들어간 때
//	unknown — 위 어느 것도 아님 (휴지통 없이 지움, 동기화 밖으로 옮김 등)
package main

import (
	"bufio"
	"encoding/json"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strings"
)

type whyReq struct {
	P string `json:"p"`
	I uint64 `json:"i"`
}

type whyAns struct {
	P   string `json:"p"`
	Why string `json:"why"`
	Act string `json:"act,omitempty"`
	PC  string `json:"pc,omitempty"`
	T   int64  `json:"t,omitempty"`
	To  string `json:"to,omitempty"`
}

func hWhyDel(w http.ResponseWriter, r *http.Request) {
	rt := getRoot(w, r)
	if rt == nil {
		return
	}
	var req []whyReq
	if err := json.NewDecoder(io.LimitReader(r.Body, 16<<20)).Decode(&req); err != nil {
		httpErr(w, 400, "bad_body", "본문을 읽지 못함")
		return
	}
	if len(req) > 20000 {
		req = req[:20000]
	}

	// 1) 동기화 기록: 이 연결에서 지움·이름 바꿈·옮김 (최근 3달, 경로마다 가장 최근 것)
	acts := map[string]actEntry{}
	if ents, err := os.ReadDir(actDir()); err == nil {
		var files []string
		for _, d := range ents {
			if strings.HasSuffix(d.Name(), ".jsonl") {
				files = append(files, d.Name())
			}
		}
		sort.Sort(sort.Reverse(sort.StringSlice(files)))
		if len(files) > 3 {
			files = files[:3]
		}
		for _, fn := range files {
			f, err := os.Open(filepath.Join(actDir(), fn))
			if err != nil {
				continue
			}
			sc := bufio.NewScanner(f)
			sc.Buffer(make([]byte, 64*1024), 1024*1024)
			for sc.Scan() {
				line := sc.Text()
				if !strings.Contains(line, `"root":"`+rt.Name+`"`) {
					continue
				}
				var e actEntry
				if json.Unmarshal([]byte(line), &e) != nil || e.Root != rt.Name {
					continue
				}
				if e.Act != "지움" && e.Act != "이름 바꿈" && e.Act != "옮김" {
					continue
				}
				if old, ok := acts[e.Path]; !ok || e.T > old.T {
					acts[e.Path] = e
				}
			}
			f.Close()
		}
	}

	// 2) inode → 지금 자리 (이 연결 먼저, 그다음 다른 연결)
	want := map[uint64]bool{}
	for _, q := range req {
		if q.I != 0 {
			want[q.I] = true
		}
	}
	where := map[uint64]string{}
	if len(want) > 0 {
		find := func(x *Root, label string) {
			if x == nil || x.Web {
				return
			}
			x.mu.Lock()
			for _, e := range x.idx {
				if want[e.I] {
					if _, ok := where[e.I]; !ok {
						where[e.I] = label + e.P
					}
				}
			}
			x.mu.Unlock()
		}
		find(rt, "")
		rootsMu.RLock()
		others := make([]*Root, 0, len(roots))
		for _, x := range roots {
			if x != rt {
				others = append(others, x)
			}
		}
		rootsMu.RUnlock()
		for _, x := range others {
			find(x, x.Name+": ")
		}
	}

	// 3) 공유 폴더의 #recycle: 연결 폴더에서 위로 올라가며 #recycle 이 있는 곳을 찾음
	recBase, recRel := "", ""
	for d := filepath.Clean(rt.Dir); ; {
		if st, err := os.Stat(filepath.Join(d, "#recycle")); err == nil && st.IsDir() {
			recBase = filepath.Join(d, "#recycle")
			recRel, _ = filepath.Rel(d, rt.Dir)
			break
		}
		up := filepath.Dir(d)
		if up == d {
			break
		}
		d = up
	}

	out := make([]whyAns, 0, len(req))
	for _, q := range req {
		a := whyAns{P: q.P, Why: "unknown"}
		// 기록: 그 경로 또는 위 폴더째
		found := false
		for p := q.P; p != "" && p != "."; p = parentRel(p) {
			if e, ok := acts[p]; ok {
				a.Why, a.Act, a.PC, a.T = "pc", e.Act, e.PC, e.T
				if e.To != "" {
					a.To = e.To + strings.TrimPrefix(q.P, p)
				}
				found = true
				break
			}
		}
		if !found && q.I != 0 {
			if to, ok := where[q.I]; ok && to != q.P {
				a.Why, a.To = "moved", to
				found = true
			}
		}
		if !found && recBase != "" {
			for p := q.P; p != "" && p != "."; p = parentRel(p) {
				fp := filepath.Join(recBase, recRel, filepath.FromSlash(p))
				if _, err := os.Lstat(fp); err == nil {
					a.Why, a.T = "recycle", changeTimeNs(fp)
					break
				}
			}
		}
		out = append(out, a)
	}
	writeJSON(w, r, out)
}

func parentRel(p string) string {
	if i := strings.LastIndex(p, "/"); i >= 0 {
		return p[:i]
	}
	return ""
}
