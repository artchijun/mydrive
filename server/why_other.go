//go:build !linux

package main

import "os"

func changeTimeNs(p string) int64 {
	st, err := os.Lstat(p)
	if err != nil {
		return 0
	}
	return st.ModTime().UnixNano()
}
