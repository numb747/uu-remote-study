package main

// 在系统文件管理器里打开收件目录或定位已收到的文件（POST /api/open）。
// 严格限制目标必须落在收件根目录（outDir）以内，防止路径穿越打开任意系统文件或执行程序。

import (
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
)

var errOpenForbidden = errors.New("只能打开收件目录内的文件")

func withinDir(base, target string) bool {
	rel, err := filepath.Rel(base, target)
	if err != nil {
		return false
	}
	if rel == "." {
		return true
	}
	if rel == ".." || strings.HasPrefix(rel, ".."+string(filepath.Separator)) || filepath.IsAbs(rel) {
		return false
	}
	return true
}

// resolveOpenTarget 校验并解析要打开的目录或文件。reqPath 为空表示打开收件根目录。
func resolveOpenTarget(outDir, reqPath string) (target string, isDir bool, err error) {
	if outDir == "" {
		return "", false, withReason(rsnLocal, errors.New("没有配置收件目录"))
	}
	absOut, err := filepath.Abs(outDir)
	if err != nil {
		return "", false, withReason(rsnLocal, err)
	}
	if strings.TrimSpace(reqPath) == "" {
		if err := os.MkdirAll(absOut, 0o755); err != nil {
			return "", false, withReason(rsnLocal, err)
		}
		if realOut, err := filepath.EvalSymlinks(absOut); err == nil {
			return realOut, true, nil
		}
		return absOut, true, nil
	}

	realOut := absOut
	if r, err := filepath.EvalSymlinks(absOut); err == nil {
		realOut = r
	}

	cand := reqPath
	if !filepath.IsAbs(cand) {
		cand = filepath.Join(absOut, cand)
	}
	cand, err = filepath.Abs(cand)
	if err != nil {
		return "", false, withReason(rsnLocal, err)
	}

	if fi, err := os.Stat(cand); err == nil {
		realTarget, err := filepath.EvalSymlinks(cand)
		if err != nil {
			return "", false, withReason(rsnLocal, err)
		}
		if withinDir(realOut, realTarget) {
			return realTarget, fi.IsDir(), nil
		}
		// 额外放行诊断页「打开所在位置」：只允许 diagDir() 下的 report-*.txt 普通文件
		if !fi.IsDir() && isDiagReportFile(realTarget) {
			return realTarget, false, nil
		}
		return "", false, errOpenForbidden
	}

	// 文件已经被用户移走或删掉时，退回打开它的父目录（仍须在收件目录内）
	parent := filepath.Dir(cand)
	realParent, perr := filepath.EvalSymlinks(parent)
	if perr == nil {
		if !withinDir(realOut, realParent) {
			return "", false, errOpenForbidden
		}
		return realParent, true, nil
	}
	if !withinDir(absOut, cand) {
		return "", false, errOpenForbidden
	}
	return "", false, withReason(rsnLocal, os.ErrNotExist)
}

func isDiagReportFile(realTarget string) bool {
	dd := diagDir()
	if dd == "" {
		return false
	}
	absDiag, err := filepath.Abs(dd)
	if err != nil {
		return false
	}
	realDiag := absDiag
	if r, err := filepath.EvalSymlinks(absDiag); err == nil {
		realDiag = r
	}
	if !withinDir(realDiag, realTarget) {
		return false
	}
	name := filepath.Base(realTarget)
	return strings.HasPrefix(name, "report-") && strings.HasSuffix(name, ".txt")
}

func openInFileManager(target string, isDir bool) error {
	var cmd *exec.Cmd
	switch runtime.GOOS {
	case "windows":
		if isDir {
			cmd = exec.Command("explorer.exe", target)
		} else {
			cmd = exec.Command("explorer.exe", "/select,"+target)
		}
	case "darwin":
		if isDir {
			cmd = exec.Command("open", target)
		} else {
			cmd = exec.Command("open", "-R", target)
		}
	default:
		dir := target
		if !isDir {
			dir = filepath.Dir(target)
		}
		cmd = exec.Command("xdg-open", dir)
	}
	if err := cmd.Start(); err != nil {
		return withReason(rsnLocal, err)
	}
	go cmd.Wait()
	return nil
}
