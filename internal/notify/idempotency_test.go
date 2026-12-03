package notify

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func keyed(h http.Handler, topic, key, body string) *httptest.ResponseRecorder {
	r := httptest.NewRequest("POST", "/v1/topics/"+topic+"/events", strings.NewReader(body))
	r.Header.Set("Authorization", "Bearer "+writer)
	r.Header.Set("Content-Type", "application/json")
	r.Header.Set("Idempotency-Key", key)
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	return w
}
func TestIdempotencyPersistsAndIsScoped(t *testing.T) {
	dir := t.TempDir()
	s := openTest(t, dir)
	h := s.Handler()
	key := "client-event-00001"
	body := `{"message":"hello"}`
	first := keyed(h, "family", key, body)
	expect(t, first, 201)
	second := keyed(h, "family", key, body)
	expect(t, second, 201)
	if first.Body.String() != second.Body.String() || second.Header().Get("Idempotency-Replayed") != "true" {
		t.Fatal("not replayed")
	}
	expect(t, keyed(h, "family", key, `{"message":"changed"}`), 409)
	expect(t, keyed(h, "family", "short", body), 400)
	expect(t, keyed(h, "other", key, body), 201)
	if s.state.Topics["family"].LastID != 1 || s.state.Topics["other"].LastID != 1 {
		t.Fatal("incorrect event count")
	}
	s.Close()
	s = openTest(t, dir)
	defer s.Close()
	third := keyed(s.Handler(), "family", key, body)
	expect(t, third, 201)
	var e Event
	if json.Unmarshal(third.Body.Bytes(), &e) != nil || e.ID != 1 || s.state.Topics["family"].LastID != 1 || s.state.Topics["other"].LastID != 1 {
		t.Fatal("restart replay failed")
	}
}
