package main

import "syscall"

// changeTimeNs: 파일 상태가 마지막으로 바뀐 때 (휴지통으로 옮긴 때) — #recycle 은 수정 시각을 그대로 두므로 ctime 을 씀
func changeTimeNs(p string) int64 {
	var st syscall.Stat_t
	if syscall.Lstat(p, &st) != nil {
		return 0
	}
	return st.Ctim.Sec*1e9 + st.Ctim.Nsec
}
