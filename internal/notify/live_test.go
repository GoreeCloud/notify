package notify

import (
	"context"
	"net/http/httptest"
	"testing"
	"time"
)

func TestLiveWakeAndTopicIsolation(t *testing.T) {
	s := openTest(t, t.TempDir())
	defer s.Close()
	h := s.Handler()
	out := make(chan *httptest.ResponseRecorder, 1)
	go func() { out <- req(h, "GET", "/v1/topics/family/events?after=0&wait=3", reader, "") }()
	deadline := time.After(time.Second)
	for len(s.waiters) == 0 {
		select {
		case <-deadline:
			t.Fatal("waiter not registered")
		default:
			time.Sleep(time.Millisecond)
		}
	}
	expect(t, req(h, "POST", "/v1/topics/other/events", writer, `{"message":"private"}`), 201)
	select {
	case <-out:
		t.Fatal("wrong topic woke subscriber")
	case <-time.After(40 * time.Millisecond):
	}
	expect(t, req(h, "POST", "/v1/topics/family/events", writer, `{"message":"hello"}`), 201)
	select {
	case w := <-out:
		expect(t, w, 200)
		if !contains(w.Body.String(), "hello") {
			t.Fatal(w.Body.String())
		}
	case <-time.After(time.Second):
		t.Fatal("subscriber did not wake")
	}
}
func contains(s, w string) bool {
	for i := 0; i+len(w) <= len(s); i++ {
		if s[i:i+len(w)] == w {
			return true
		}
	}
	return false
}
func TestWaitTimeoutAndCancel(t *testing.T) {
	s := openTest(t, t.TempDir())
	defer s.Close()
	h := s.Handler()
	expect(t, req(h, "GET", "/v1/topics/family/events?wait=1", reader, ""), 400)
	expect(t, req(h, "GET", "/v1/topics/family/events?after=0&wait=11", reader, ""), 400)
	expect(t, req(h, "GET", "/v1/topics/family/events?after=0&wait=1", reader, ""), 200)
	ctx, cancel := context.WithCancel(context.Background())
	r := httptest.NewRequest("GET", "/v1/topics/family/events?after=0&wait=10", nil).WithContext(ctx)
	r.Header.Set("Authorization", "Bearer "+reader)
	done := make(chan struct{})
	go func() { h.ServeHTTP(httptest.NewRecorder(), r); close(done) }()
	cancel()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("cancel did not stop waiter")
	}
}
