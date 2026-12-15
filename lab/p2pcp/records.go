package main

// 桌面端持久化收发记录（records.json，最多保留 100 条）与事件追踪器。
// 每次传输结束（@DONE / @ERROR / @CANCELED）落盘一条记录，并经 SSE 推 @RECORD 给网页；
// @CHECK 到达后再补齐或升级实际连接方式（direct / ipv6 / relay / upgraded）。

import (
	"encoding/json"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"
)

const maxRecords = 100

type xferRecord struct {
	ID     string  `json:"id"`
	At     int64   `json:"at"`
	Dir    string  `json:"dir"`
	Friend string  `json:"friend"`
	Name   string  `json:"name"`
	Path   string  `json:"path,omitempty"`
	Size   uint64  `json:"size"`
	Sec    float64 `json:"sec,omitempty"`
	Mbps   float64 `json:"mbps,omitempty"`
	Status string  `json:"status"` // ok | fail | canceled | peer_canceled
	Link   string  `json:"link,omitempty"`
	Via    string  `json:"via,omitempty"`
	Reason string  `json:"reason,omitempty"`
	Detail string  `json:"detail,omitempty"`
}

type recordStore struct {
	mu    sync.Mutex
	path  string
	items []xferRecord
	byCh  map[string]string // 通道 → 最近一条记录 ID（供 @CHECK 补齐链路徽标）
}

func newRecordStore(cfg string) *recordStore {
	s := &recordStore{
		path: filepath.Join(cfg, "records.json"),
		byCh: map[string]string{},
	}
	s.load()
	return s
}

func (s *recordStore) load() {
	if s.path == "" {
		return
	}
	defer lockFile(s.path + ".lock")()
	b, err := os.ReadFile(s.path)
	if err != nil {
		return
	}
	var items []xferRecord
	if json.Unmarshal(b, &items) != nil {
		return
	}
	if len(items) > maxRecords {
		items = items[:maxRecords]
	}
	s.items = items
}

func (s *recordStore) saveLocked() error {
	if s.path == "" {
		return nil
	}
	if err := os.MkdirAll(filepath.Dir(s.path), 0o700); err != nil {
		return err
	}
	defer lockFile(s.path + ".lock")()
	if s.items == nil {
		return writeJSON(s.path, []xferRecord{})
	}
	return writeJSON(s.path, s.items)
}

func (s *recordStore) list() []xferRecord {
	s.mu.Lock()
	defer s.mu.Unlock()
	if len(s.items) == 0 {
		return []xferRecord{}
	}
	return slices.Clone(s.items)
}

func (s *recordStore) add(ch string, r xferRecord) xferRecord {
	s.mu.Lock()
	defer s.mu.Unlock()
	if r.ID == "" {
		r.ID = "rec-" + randHex(6)
	}
	s.items = append([]xferRecord{r}, s.items...)
	if len(s.items) > maxRecords {
		s.items = slices.Clone(s.items[:maxRecords])
	}
	if ch != "" {
		s.byCh[ch] = r.ID
	}
	_ = s.saveLocked()
	return r
}

// patchLink 在 @CHECK 到达时为同一通道刚刚产生的记录补齐链路方式（直连 / IPv6 / 中继 / 已升级直连）
func (s *recordStore) patchLink(ch, link, via string) (xferRecord, bool) {
	if link == "" && via == "" {
		return xferRecord{}, false
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	id := s.byCh[ch]
	if id == "" {
		return xferRecord{}, false
	}
	for i := range s.items {
		if s.items[i].ID != id {
			continue
		}
		changed := false
		if link != "" && s.items[i].Link != link {
			// upgraded 优先级高于 relay/direct，避免被弱信息覆盖
			if s.items[i].Link == "" || link == "upgraded" || s.items[i].Link == "relay" {
				s.items[i].Link = link
				changed = true
			}
		}
		if via != "" && (s.items[i].Via == "" || link == "upgraded") && s.items[i].Via != via {
			s.items[i].Via = via
			changed = true
		}
		if !changed {
			return xferRecord{}, false
		}
		_ = s.saveLocked()
		return s.items[i], true
	}
	return xferRecord{}, false
}

func (s *recordStore) clear() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.items = []xferRecord{}
	s.byCh = map[string]string{}
	return s.saveLocked()
}

// ---------------- 事件追踪：把 @ 行转成持久化记录 ----------------

type chTrack struct {
	friend string
	name   string
	link   string
	via    string
	reason string
	human  string
	action string
}

type recordTracker struct {
	mu    sync.Mutex
	store *recordStore
	pub   func(ch, line string, keep bool)
	chs   map[string]*chTrack
}

func newRecordTracker(store *recordStore, pub func(ch, line string, keep bool)) *recordTracker {
	return &recordTracker{
		store: store,
		pub:   pub,
		chs:   map[string]*chTrack{},
	}
}

func (t *recordTracker) get(ch string) *chTrack {
	tr := t.chs[ch]
	if tr == nil {
		tr = &chTrack{}
		t.chs[ch] = tr
	}
	return tr
}

// onLine 在通道产生 @ 行时更新追踪态，必要时落盘并补发 @RECORD
func (t *recordTracker) onLine(ch, line string, at int64) {
	if t == nil || t.store == nil || ch == "pair" || ch == "pick" || ch == "" {
		return
	}
	f := strings.Fields(line)
	if len(f) == 0 {
		return
	}
	var newRec *xferRecord
	var patched *xferRecord

	t.mu.Lock()
	tr := t.get(ch)
	dir := "recv"
	if strings.HasPrefix(ch, "send") {
		dir = "send"
	}
	switch f[0] {
	case "@TO":
		tr.friend = strings.TrimSpace(strings.TrimPrefix(line, "@TO "))
		tr.name, tr.link, tr.via, tr.reason, tr.human, tr.action = "", "", "", "", "", ""
	case "@LINK":
		if len(f) >= 2 {
			tr.link = f[1]
		}
		if len(f) >= 3 {
			tr.via = f[2]
		}
	case "@PROGRESS":
		if len(f) >= 6 {
			tr.name = strings.Join(f[5:], " ")
		}
	case "@REASON":
		if len(f) >= 2 {
			tr.reason = f[1]
			rest := strings.TrimSpace(strings.TrimPrefix(line, "@REASON "+f[1]))
			if i := strings.Index(rest, "。"); i >= 0 {
				tr.human, tr.action = rest[:i], strings.TrimPrefix(rest[i:], "。")
			} else {
				tr.human, tr.action = rest, ""
			}
		}
	case "@DONE":
		// @DONE <dir> <size> <sec> <mbps> <pathOrName...>
		if len(f) >= 6 {
			size, _ := strconv.ParseUint(f[2], 10, 64)
			sec, _ := strconv.ParseFloat(f[3], 64)
			mbps, _ := strconv.ParseFloat(f[4], 64)
			target := strings.Join(f[5:], " ")
			name := filepath.Base(target)
			friend := tr.friend
			recPath := ""
			if dir == "recv" {
				friend = filepath.Base(filepath.Dir(target))
				recPath = target
			}
			r := xferRecord{
				At:     at,
				Dir:    dir,
				Friend: friend,
				Name:   name,
				Path:   recPath,
				Size:   size,
				Sec:    sec,
				Mbps:   mbps,
				Status: "ok",
				Link:   tr.link,
				Via:    tr.via,
			}
			newRec = &r
			tr.reason, tr.human, tr.action = "", "", ""
		}
	case "@ERROR":
		raw := strings.TrimPrefix(line, "@ERROR ")
		friend := tr.friend
		if friend == "" {
			friend = extractFriendFromMsg(raw)
		}
		detail := raw
		if tr.human != "" {
			if tr.action != "" {
				detail = tr.human + "：" + tr.action + "（" + raw + "）"
			} else {
				detail = tr.human + "（" + raw + "）"
			}
		}
		r := xferRecord{
			At:     at,
			Dir:    dir,
			Friend: friend,
			Name:   tr.name,
			Status: "fail",
			Link:   tr.link,
			Via:    tr.via,
			Reason: tr.reason,
			Detail: detail,
		}
		newRec = &r
		tr.reason, tr.human, tr.action = "", "", ""
	case "@CANCELED":
		if len(f) >= 2 {
			status := "canceled"
			rsn := rsnCanceled
			if f[1] == "peer" {
				status = "peer_canceled"
				rsn = rsnPeerCanceled
			}
			msg := strings.Join(f[2:], " ")
			friend := tr.friend
			if friend == "" {
				friend = extractFriendFromMsg(msg)
			}
			r := xferRecord{
				At:     at,
				Dir:    dir,
				Friend: friend,
				Name:   tr.name,
				Status: status,
				Link:   tr.link,
				Via:    tr.via,
				Reason: rsn,
				Detail: msg,
			}
			newRec = &r
			tr.reason, tr.human, tr.action = "", "", ""
		}
	case "@CHECK":
		raw := strings.TrimPrefix(line, "@CHECK ")
		var hr histRec
		if json.Unmarshal([]byte(raw), &hr) == nil {
			link, via := linkFromHist(hr)
			if link != "" {
				tr.link = link
			}
			if via != "" {
				tr.via = via
			}
			if link != "" || via != "" {
				if u, ok := t.store.patchLink(ch, link, via); ok {
					patched = &u
				}
			}
		}
	case "@END":
		delete(t.chs, ch)
	}
	t.mu.Unlock()

	if newRec != nil {
		saved := t.store.add(ch, *newRec)
		if b, err := json.Marshal(saved); err == nil && t.pub != nil {
			t.pub(ch, "@RECORD "+string(b), false)
		}
	}
	if patched != nil {
		if b, err := json.Marshal(*patched); err == nil && t.pub != nil {
			t.pub(ch, "@RECORD "+string(b), false)
		}
	}
}

func linkFromHist(hr histRec) (link, via string) {
	if hr.UpgradedVia != "" {
		return "upgraded", hr.UpgradedVia
	}
	if hr.Actual == "中继" {
		return "relay", hr.Via
	}
	if hr.Actual == "直连" && hr.Via != "" {
		if strings.Contains(hr.Via, "]") || strings.Count(hr.Via, ":") > 1 {
			return "ipv6", hr.Via
		}
		return "direct", hr.Via
	}
	return "", ""
}

func extractFriendFromMsg(s string) string {
	// 匹配形如「收「好友名」的文件：…」的中文引号提取
	const prefix = "收「"
	i := strings.Index(s, prefix)
	if i < 0 {
		return ""
	}
	rest := s[i+len(prefix):]
	j := strings.Index(rest, "」")
	if j <= 0 {
		return ""
	}
	return rest[:j]
}
