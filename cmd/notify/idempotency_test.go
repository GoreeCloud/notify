package main

import (
	"bytes"
	"context"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestPublishKey(t *testing.T) {
	p := filepath.Join(t.TempDir(), "token")
	if e := os.WriteFile(p, []byte(strings.Repeat("a", 64)), 0600); e != nil {
		t.Fatal(e)
	}
	s := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "POST" || r.Header.Get("Idempotency-Key") != "client-event-1234" {
			t.Error("wrong request")
		}
		w.WriteHeader(201)
		w.Write([]byte(`{"id":1}`))
	}))
	defer s.Close()
	a := []string{"-origin", s.URL, "-topic", "family", "-token-file", p, "-idempotency-key", "client-event-1234"}
	if e := run(context.Background(), append([]string{"read"}, a...), strings.NewReader(""), &bytes.Buffer{}); e == nil {
		t.Fatal("read accepted key")
	}
	if e := run(context.Background(), append([]string{"publish"}, a...), strings.NewReader("hello"), &bytes.Buffer{}); e != nil {
		t.Fatal(e)
	}
}
