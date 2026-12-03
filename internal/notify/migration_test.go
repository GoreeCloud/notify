package notify

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
)

func legacyFixture(t *testing.T, root string, st legacySnapshot, key []byte) []byte {
	t.Helper()
	if e := os.Mkdir(root, 0700); e != nil {
		t.Fatal(e)
	}
	if e := os.WriteFile(filepath.Join(root, ".lock"), nil, 0600); e != nil {
		t.Fatal(e)
	}
	raw, e := json.Marshal(st)
	if e != nil {
		t.Fatal(e)
	}
	raw, e = encodeStorage(raw, key)
	if e != nil {
		t.Fatal(e)
	}
	if e = os.WriteFile(filepath.Join(root, "events.json"), raw, 0600); e != nil {
		t.Fatal(e)
	}
	return raw
}
func TestLegacyMigrationPreservesHistory(t *testing.T) {
	for _, key := range [][]byte{nil, bytes.Repeat([]byte{7}, 32)} {
		root := t.TempDir()
		src := filepath.Join(root, "source")
		dst := filepath.Join(root, "copy")
		st := legacySnapshot{Version: 1, LastID: 5, Floor: 2, Events: []Event{{3, "family", "", "first", 3, "2026-01-01T00:00:00Z"}, {4, "other", "", "hidden", 3, "2026-01-01T00:00:00Z"}, {5, "family", "", "last", 3, "2026-01-01T00:00:00Z"}}, Keys: map[string]uint64{strings.Repeat("c", 64): 5}}
		raw := legacyFixture(t, src, st, key)
		lock, e := os.OpenFile(filepath.Join(src, ".lock"), os.O_RDWR, 0)
		if e != nil {
			t.Fatal(e)
		}
		if e = syscall.Flock(int(lock.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); e != nil {
			t.Fatal(e)
		}
		if e = MigrateLegacyCopy(src, dst, testConfig(), key); e == nil {
			t.Fatal("active source accepted")
		}
		lock.Close()
		if e = MigrateLegacyCopy(src, dst, testConfig(), key); e != nil {
			t.Fatal(e)
		}
		if e = MigrateLegacyCopy(src, dst, testConfig(), key); e == nil {
			t.Fatal("existing destination accepted")
		}
		got, e := os.ReadFile(filepath.Join(src, "events.json"))
		if e != nil || !bytes.Equal(raw, got) {
			t.Fatal("source changed")
		}
		s, e := OpenWithKey(dst, testConfig(), key)
		if e != nil {
			t.Fatal(e)
		}
		if s.state.Topics["family"].LastID != 2 || s.state.Topics["other"].LastID != 1 || s.state.Topics["family"].Keys[strings.Repeat("c", 64)] != 2 {
			t.Fatal("mapping incorrect")
		}
		w := req(s.Handler(), "GET", "/v1/topics/family/events", reader, "")
		expect(t, w, 200)
		if !strings.Contains(w.Body.String(), "first") || !strings.Contains(w.Body.String(), "last") || strings.Contains(w.Body.String(), "hidden") {
			t.Fatal("migration replay failed")
		}
		s.Close()
	}
}
func TestMigrationRefusesOverflow(t *testing.T) {
	root := t.TempDir()
	src := filepath.Join(root, "source")
	dst := filepath.Join(root, "copy")
	st := legacySnapshot{Version: 1, LastID: MaxRetained + 1}
	for i := uint64(1); i <= st.LastID; i++ {
		st.Events = append(st.Events, Event{i, "family", "", "keep", 3, "2026-01-01T00:00:00Z"})
	}
	raw := legacyFixture(t, src, st, nil)
	if e := MigrateLegacyCopy(src, dst, testConfig(), nil); e == nil {
		t.Fatal("lossy conversion accepted")
	}
	if _, e := os.Stat(dst); !os.IsNotExist(e) {
		t.Fatal("destination unexpectedly created")
	}
	got, e := os.ReadFile(filepath.Join(src, "events.json"))
	if e != nil || !bytes.Equal(raw, got) {
		t.Fatal("source changed")
	}
}
