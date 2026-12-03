package notify

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

const writer = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
const reader = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"

func testConfig() Config {
	a, _ := DigestToken(writer)
	b, _ := DigestToken(reader)
	return Config{Credentials: []Credential{{SHA256: a, Read: []string{"family", "other"}, Write: []string{"family", "other"}}, {SHA256: b, Read: []string{"family"}}}}
}
func req(h http.Handler, method, path, token, body string) *httptest.ResponseRecorder {
	r := httptest.NewRequest(method, path, strings.NewReader(body))
	if token != "" {
		r.Header.Set("Authorization", "Bearer "+token)
	}
	r.Header.Set("Content-Type", "application/json")
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	return w
}
func expect(t *testing.T, w *httptest.ResponseRecorder, code int) {
	t.Helper()
	if w.Code != code {
		t.Fatalf("want %d got %d: %s", code, w.Code, w.Body.String())
	}
}
func openTest(t *testing.T, dir string) *Server {
	t.Helper()
	if err := os.Chmod(dir, 0700); err != nil {
		t.Fatal(err)
	}
	s, err := Open(dir, testConfig())
	if err != nil {
		t.Fatal(err)
	}
	return s
}
func TestAuthIsolationAndPersistence(t *testing.T) {
	dir := t.TempDir()
	s := openTest(t, dir)
	h := s.Handler()
	expect(t, req(h, "GET", "/healthz", "", ""), 200)
	expect(t, req(h, "GET", "/v1/topics/family/events", "", ""), 401)
	expect(t, req(h, "POST", "/v1/topics/family/events", reader, `{"message":"blocked"}`), 403)
	expect(t, req(h, "GET", "/v1/topics/other/events", reader, ""), 403)
	expect(t, req(h, "POST", "/v1/topics/other/events", writer, `{"message":"private"}`), 201)
	expect(t, req(h, "POST", "/v1/topics/family/events", writer, `{"message":"hello","title":"Family"}`), 201)
	expect(t, req(h, "POST", "/v1/topics/family/events", writer, `{"message":"again","priority":5}`), 201)
	w := req(h, "GET", "/v1/topics/family/events?limit=1", reader, "")
	expect(t, w, 200)
	var batch struct {
		Events []Event `json:"events"`
		Next   uint64  `json:"next_cursor"`
	}
	if err := json.Unmarshal(w.Body.Bytes(), &batch); err != nil || len(batch.Events) != 1 || batch.Events[0].ID != 1 || batch.Next != 1 {
		t.Fatalf("invalid page: %s", w.Body.String())
	}
	if _, err := Open(dir, testConfig()); err == nil {
		t.Fatal("second process lock not enforced")
	}
	if err := s.Close(); err != nil {
		t.Fatal(err)
	}
	s = openTest(t, dir)
	defer s.Close()
	w = req(s.Handler(), "GET", "/v1/topics/family/events?after=1", reader, "")
	expect(t, w, 200)
	if err := json.Unmarshal(w.Body.Bytes(), &batch); err != nil || len(batch.Events) != 1 || batch.Events[0].ID != 2 || batch.Next != 2 {
		t.Fatalf("invalid restart replay: %s", w.Body.String())
	}
	if strings.Contains(w.Body.String(), "private") {
		t.Fatal("cross-topic disclosure")
	}
	expect(t, req(s.Handler(), "POST", "/v1/topics/family/events", writer, `{"message":"next"}`), 201)
}
func TestValidation(t *testing.T) {
	s := openTest(t, t.TempDir())
	defer s.Close()
	h := s.Handler()
	for _, body := range []string{`{}`, `{"message":" "}`, `{"message":"x","priority":6}`, `{"message":"x","unknown":1}`, `{"message":"x"} {}`} {
		expect(t, req(h, "POST", "/v1/topics/family/events", writer, body), 400)
	}
	expect(t, req(h, "POST", "/v1/topics/family/events", writer, `{"message":"`+strings.Repeat("a", 9000)+`"}`), 413)
	expect(t, req(h, "GET", "/v1/topics/family/events?after=-1", reader, ""), 400)
	expect(t, req(h, "GET", "/v1/topics/family/events?limit=101", reader, ""), 400)
	expect(t, req(h, "GET", "/v1/topics/family/events?after=1", reader, ""), 400)
	expect(t, req(h, "GET", "/v1/topics/family/events?limit=1&limit=2", reader, ""), 400)
	expect(t, req(h, "GET", "/v1/topics/family/events?unexpected=1", reader, ""), 400)
	expect(t, req(h, "DELETE", "/v1/topics/family/events", writer, ""), 405)
	expect(t, req(h, "GET", "/v1/topics/%2e%2e/events", reader, ""), 404)
}
func TestRetentionAndExpiredCursor(t *testing.T) {
	dir := t.TempDir()
	s := openTest(t, dir)
	defer s.Close()
	h := topicHistory{}
	for i := 1; i <= MaxRetained; i++ {
		h.Events = append(h.Events, Event{uint64(i), "family", "", "hello", 3, "2026-01-01T00:00:00Z"})
	}
	h.LastID = MaxRetained
	s.state.Topics["family"] = h
	expect(t, req(s.Handler(), "POST", "/v1/topics/family/events", writer, `{"message":"new"}`), 201)
	h = s.state.Topics["family"]
	if len(h.Events) != MaxRetained || h.Floor != 1 || h.Events[0].ID != 2 {
		t.Fatal("retention failed")
	}
	expect(t, req(s.Handler(), "GET", "/v1/topics/family/events?after=0", reader, ""), 410)
	expect(t, req(s.Handler(), "GET", "/v1/topics/family/events", reader, ""), 200)
}
func TestConfigAndCorruptState(t *testing.T) {
	dir := t.TempDir()
	p := filepath.Join(dir, "config.json")
	digest, _ := DigestToken(writer)
	cfg := fmt.Sprintf(`{"credentials":[{"sha256":"%s","read":["family"],"write":[]}]}`, digest)
	if err := os.WriteFile(p, []byte(cfg), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadConfig(p); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(p, 0644); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadConfig(p); err == nil {
		t.Fatal("world-readable config accepted")
	}
	if err := os.Chmod(dir, 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "events.json"), []byte("corrupt"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := Open(dir, testConfig()); err == nil {
		t.Fatal("corrupt state accepted")
	}
}
