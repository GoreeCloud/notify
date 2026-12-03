package notify

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestTopicRetentionIsolation(t *testing.T) {
	dir := t.TempDir()
	s := openTest(t, dir)
	h := s.Handler()
	expect(t, req(h, "POST", "/v1/topics/family/events", writer, `{"message":"retain me"}`), 201)
	for i := 0; i < MaxRetained+3; i++ {
		expect(t, req(h, "POST", "/v1/topics/other/events", writer, `{"message":"other traffic"}`), 201)
	}
	w := req(h, "GET", "/v1/topics/family/events?after=0", reader, "")
	expect(t, w, 200)
	var b struct {
		Events []Event
		Next   uint64 `json:"next_cursor"`
	}
	if json.Unmarshal(w.Body.Bytes(), &b) != nil || len(b.Events) != 1 || b.Events[0].ID != 1 || b.Next != 1 {
		t.Fatal("cross-topic cursor/retention leak")
	}
	expect(t, req(h, "GET", "/v1/topics/other/events?after=0", writer, ""), 410)
	s.Close()
	s = openTest(t, dir)
	defer s.Close()
	w = req(s.Handler(), "GET", "/v1/topics/family/events?after=1", reader, "")
	expect(t, w, 200)
	if !strings.Contains(w.Body.String(), `"next_cursor":1`) {
		t.Fatal("restart cursor changed")
	}
}
func TestLegacySnapshotRefused(t *testing.T) {
	dir := t.TempDir()
	if err := os.Chmod(dir, 0700); err != nil {
		t.Fatal(err)
	}
	p := filepath.Join(dir, "events.json")
	raw := []byte(`{"version":1,"last_id":0,"floor":0,"events":[]}`)
	if err := os.WriteFile(p, raw, 0600); err != nil {
		t.Fatal(err)
	}
	if s, e := Open(dir, testConfig()); e == nil {
		s.Close()
		t.Fatal("legacy accepted")
	}
	got, e := os.ReadFile(p)
	if e != nil || string(got) != string(raw) {
		t.Fatal("legacy modified")
	}
}
func TestTopicCapacity(t *testing.T) {
	cfg := testConfig()
	for i := 0; i < MaxTopics; i++ {
		cfg.Credentials[0].Read = append(cfg.Credentials[0].Read, fmt.Sprintf("extra%d", i))
	}
	if cfg.validate() == nil {
		t.Fatal("unbounded topic configuration")
	}
}
