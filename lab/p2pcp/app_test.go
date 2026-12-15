package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestRecordStorePersistenceAndLimit(t *testing.T) {
	cfg := t.TempDir()
	s := newRecordStore(cfg)
	if len(s.list()) != 0 {
		t.Fatalf("expected empty store, got %d", len(s.list()))
	}

	for i := range 105 {
		s.add(fmt.Sprintf("send:%d", i), xferRecord{
			At:     int64(1000 + i),
			Dir:    "send",
			Friend: "好友A",
			Name:   fmt.Sprintf("f-%03d.bin", i),
			Size:   uint64(i + 1),
			Status: "ok",
			Link:   "relay",
		})
	}
	got := s.list()
	if len(got) != maxRecords {
		t.Fatalf("expected %d records, got %d", maxRecords, len(got))
	}
	if got[0].Name != "f-104.bin" || got[len(got)-1].Name != "f-005.bin" {
		t.Fatalf("unexpected order: first=%s last=%s", got[0].Name, got[len(got)-1].Name)
	}

	// patchLink 能把刚加的记录升级为 upgraded
	upd, ok := s.patchLink("send:104", "upgraded", "198.51.100.2:9000")
	if !ok || upd.Link != "upgraded" || upd.Via != "198.51.100.2:9000" {
		t.Fatalf("patchLink failed: ok=%v rec=%+v", ok, upd)
	}

	// 重新从磁盘加载验证持久化
	s2 := newRecordStore(cfg)
	reloaded := s2.list()
	if len(reloaded) != maxRecords || reloaded[0].Link != "upgraded" || reloaded[0].Name != "f-104.bin" {
		t.Fatalf("reload mismatch: len=%d first=%+v", len(reloaded), reloaded[0])
	}

	if err := s2.clear(); err != nil {
		t.Fatalf("clear: %v", err)
	}
	if len(newRecordStore(cfg).list()) != 0 {
		t.Fatalf("expected empty after clear")
	}
}

func TestResolveOpenTargetSecurity(t *testing.T) {
	base := t.TempDir()
	outDir := filepath.Join(base, "out")
	outsideDir := filepath.Join(base, "outside")
	if err := os.MkdirAll(filepath.Join(outDir, "好友A"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(outsideDir, 0o755); err != nil {
		t.Fatal(err)
	}
	okFile := filepath.Join(outDir, "好友A", "video.mp4")
	if err := os.WriteFile(okFile, []byte("ok"), 0o644); err != nil {
		t.Fatal(err)
	}
	secretFile := filepath.Join(outsideDir, "secret.txt")
	if err := os.WriteFile(secretFile, []byte("nope"), 0o644); err != nil {
		t.Fatal(err)
	}

	// 空路径 -> 收件根目录
	target, isDir, err := resolveOpenTarget(outDir, "")
	if err != nil || !isDir || target != outDir {
		t.Fatalf("empty reqPath: target=%q isDir=%v err=%v", target, isDir, err)
	}

	// 目录内文件 -> 通过
	target, isDir, err = resolveOpenTarget(outDir, okFile)
	if err != nil || isDir || target != okFile {
		t.Fatalf("okFile: target=%q isDir=%v err=%v", target, isDir, err)
	}

	// 目录内已删除文件 -> 退回存在的合法父目录
	missingInFriend := filepath.Join(outDir, "好友A", "deleted.mp4")
	target, isDir, err = resolveOpenTarget(outDir, missingInFriend)
	if err != nil || !isDir || target != filepath.Join(outDir, "好友A") {
		t.Fatalf("missingInFriend: target=%q isDir=%v err=%v", target, isDir, err)
	}

	// 相对路径穿越 / 绝对外部路径 -> 一律拒绝
	for _, bad := range []string{"../outside/secret.txt", secretFile, "/etc/passwd"} {
		if _, _, err := resolveOpenTarget(outDir, bad); !errors.Is(err, errOpenForbidden) {
			t.Fatalf("expected forbidden for %q, got %v", bad, err)
		}
	}

	// 指向目录外的符号链接 -> 一律拒绝
	sym := filepath.Join(outDir, "好友A", "escape.txt")
	if err := os.Symlink(secretFile, sym); err == nil {
		if _, _, err := resolveOpenTarget(outDir, sym); !errors.Is(err, errOpenForbidden) {
			t.Fatalf("expected forbidden for symlink %q, got %v", sym, err)
		}
	}

	// 诊断目录白名单：只允许 report-*.txt，拒绝其他文件
	cacheDir := filepath.Join(base, "cache")
	t.Setenv("XDG_CACHE_HOME", cacheDir)
	dd := diagDir()
	if err := os.MkdirAll(dd, 0o755); err != nil {
		t.Fatal(err)
	}
	repFile := filepath.Join(dd, "report-test.txt")
	if err := os.WriteFile(repFile, []byte("report"), 0o600); err != nil {
		t.Fatal(err)
	}
	otherFile := filepath.Join(dd, "other.txt")
	if err := os.WriteFile(otherFile, []byte("other"), 0o600); err != nil {
		t.Fatal(err)
	}
	if target, isDir, err := resolveOpenTarget(outDir, repFile); err != nil || isDir || target != repFile {
		t.Fatalf("diag report expected allowed, got target=%q isDir=%v err=%v", target, isDir, err)
	}
	if _, _, err := resolveOpenTarget(outDir, otherFile); !errors.Is(err, errOpenForbidden) {
		t.Fatalf("diag other.txt expected forbidden, got %v", err)
	}
}

func TestAppOpenEndpointAuthAndTraversal(t *testing.T) {
	cfg := t.TempDir()
	outDir := filepath.Join(t.TempDir(), "recv")
	info := appInfo{Port: 19999, Token: "testtoken123", PID: os.Getpid()}
	a := newApp(opts{config: cfg, out: outDir}, cfg, info)
	h := a.routes()
	host := fmt.Sprintf("127.0.0.1:%d", info.Port)

	doReq := func(withCookie bool, origin, body string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(http.MethodPost, "http://"+host+"/api/open", strings.NewReader(body))
		req.Host = host
		if origin != "" {
			req.Header.Set("Origin", origin)
		}
		if withCookie {
			req.AddCookie(&http.Cookie{Name: appCookie, Value: info.Token})
		}
		rr := httptest.NewRecorder()
		h.ServeHTTP(rr, req)
		return rr
	}

	if rr := doReq(false, "http://"+host, `{"path":""}`); rr.Code != http.StatusForbidden {
		t.Fatalf("no cookie expected 403, got %d", rr.Code)
	}
	if rr := doReq(true, "https://evil.example", `{"path":""}`); rr.Code != http.StatusForbidden {
		t.Fatalf("bad origin expected 403, got %d", rr.Code)
	}
	if rr := doReq(true, "http://"+host, `{"path":"/etc/passwd"}`); rr.Code != http.StatusForbidden {
		t.Fatalf("traversal expected 403, got %d", rr.Code)
	}
}

func TestReporterCheckAndLinkWithSink(t *testing.T) {
	var lines []string
	rep := &reporter{
		machine: false,
		sink:    func(s string) { lines = append(lines, s) },
	}
	rep.linkMode("ipv6", "[2001:db8::1]:4000")
	rep.check(histRec{Actual: "直连", Via: "[2001:db8::1]:4000", Predict: predYes})

	if len(lines) != 2 {
		t.Fatalf("expected 2 lines, got %v", lines)
	}
	if lines[0] != "@LINK ipv6 [2001:db8::1]:4000" {
		t.Fatalf("unexpected link line: %q", lines[0])
	}
	if !strings.HasPrefix(lines[1], "@CHECK ") {
		t.Fatalf("unexpected check line: %q", lines[1])
	}
}

func TestAppRecordTracker(t *testing.T) {
	cfg := t.TempDir()
	outDir := filepath.Join(t.TempDir(), "out")
	if _, err := loadIdentity(cfg); err != nil {
		t.Fatal(err)
	}
	info := appInfo{Port: 19998, Token: "tok", PID: os.Getpid()}
	a := newApp(opts{config: cfg, out: outDir}, cfg, info)

	c, _, done := a.h.subscribe()
	defer done()

	pubSend := a.h.pub("send:1")
	pubSend("@TO 好友甲")
	pubSend("@LINK relay 198.51.100.9:3478")
	pubSend("@PROGRESS send 1024 2048 12.5 demo.zip")
	pubSend("@DONE send 2048 1.500 10.9 demo.zip")
	checkBytes, _ := json.Marshal(histRec{Actual: "中继", UpgradedVia: "203.0.113.8:5555"})
	pubSend("@CHECK " + string(checkBytes))
	pubSend("@END")

	pubRecv := a.h.pub("recv")
	pubRecv("@LINK direct 203.0.113.9:6666")
	pubRecv("@PROGRESS recv 512 1024 8.0 clip.mp4")
	pubRecv("@REASON peer_offline 对方没在线。请对方打开 P2P 直传")
	pubRecv("@ERROR 收「好友乙」的文件：对方没在线")

	// 验证 SSE 事件里包含 @RECORD，且 @CHECK 把记录更新为 upgraded
	var recEvents []xferRecord
	timeout := time.After(time.Second)
drain:
	for {
		select {
		case ev := <-c:
			if rest, ok := strings.CutPrefix(ev.Line, "@RECORD "); ok {
				var r xferRecord
				if err := json.Unmarshal([]byte(rest), &r); err != nil {
					t.Fatal(err)
				}
				recEvents = append(recEvents, r)
			}
		case <-timeout:
			break drain
		default:
			if len(recEvents) >= 3 {
				break drain
			}
			time.Sleep(5 * time.Millisecond)
		}
	}
	if len(recEvents) != 3 {
		t.Fatalf("expected 3 @RECORD events (send ok + upgraded patch + recv fail), got %d", len(recEvents))
	}
	if recEvents[1].ID != recEvents[0].ID || recEvents[1].Link != "upgraded" || recEvents[1].Via != "203.0.113.8:5555" {
		t.Fatalf("expected patched upgraded record, got %+v", recEvents[1])
	}

	// 验证 /api/state 返回持久化记录
	req := httptest.NewRequest(http.MethodGet, fmt.Sprintf("http://127.0.0.1:%d/api/state", info.Port), nil)
	req.Host = fmt.Sprintf("127.0.0.1:%d", info.Port)
	req.AddCookie(&http.Cookie{Name: appCookie, Value: info.Token})
	rr := httptest.NewRecorder()
	a.routes().ServeHTTP(rr, req)
	if rr.Code != 200 {
		t.Fatalf("/api/state status=%d body=%s", rr.Code, rr.Body.String())
	}
	var st struct {
		Records []xferRecord `json:"records"`
	}
	if err := json.Unmarshal(rr.Body.Bytes(), &st); err != nil {
		t.Fatal(err)
	}
	if len(st.Records) != 2 {
		t.Fatalf("expected 2 persisted records, got %d", len(st.Records))
	}
	if st.Records[0].Status != "fail" || st.Records[0].Friend != "好友乙" || st.Records[0].Reason != "peer_offline" {
		t.Fatalf("unexpected newest record: %+v", st.Records[0])
	}
	if st.Records[1].Status != "ok" || st.Records[1].Link != "upgraded" || !bytes.Contains(rr.Body.Bytes(), []byte("demo.zip")) {
		t.Fatalf("unexpected send record: %+v", st.Records[1])
	}
}
