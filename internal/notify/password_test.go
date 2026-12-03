package notify

import (
	"encoding/json"
	"net/http/httptest"
	"os"
	"testing"
	"time"
)

func TestPasswordSession(t *testing.T) {
	salt, digest, e := HashPassword("synthetic-test-password")
	if e != nil {
		t.Fatal(e)
	}
	cfg := testConfig()
	cfg.Accounts = []Account{{Username: "alice", Salt: salt, PasswordHash: digest, Read: []string{"family"}}}
	dir := t.TempDir()
	if err := os.Chmod(dir, 0700); err != nil {
		t.Fatal(err)
	}
	s, e := Open(dir, cfg)
	if e != nil {
		t.Fatal(e)
	}
	defer s.Close()
	h := s.Handler()
	login := func(user, pass string) *httptest.ResponseRecorder {
		r := httptest.NewRequest("POST", "/v1/session", nil)
		r.SetBasicAuth(user, pass)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		return w
	}
	expect(t, login("alice", "synthetic-wrong-password"), 401)
	expect(t, login("alice", "synthetic-test-password"), 429)
	s.auth.mu.Lock()
	s.auth.nextAttempt = time.Time{}
	s.auth.mu.Unlock()
	w := login("alice", "synthetic-test-password")
	expect(t, w, 201)
	var session struct{ Token string }
	if json.Unmarshal(w.Body.Bytes(), &session) != nil || !tokenPattern.MatchString(session.Token) {
		t.Fatal("invalid session")
	}
	expect(t, req(h, "GET", "/v1/topics/family/events", session.Token, ""), 200)
	expect(t, req(h, "GET", "/v1/topics/other/events", session.Token, ""), 403)
	expect(t, req(h, "POST", "/v1/topics/family/events", session.Token, `{"message":"blocked"}`), 403)
	expect(t, req(h, "GET", "/v1/topics", session.Token, ""), 200)
	expect(t, req(h, "DELETE", "/v1/session", session.Token, ""), 200)
	expect(t, req(h, "GET", "/v1/topics/family/events", session.Token, ""), 401)
}
