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

func TestLongPollOption(t *testing.T) {
	p := filepath.Join(t.TempDir(), "token")
	if e := os.WriteFile(p, []byte(strings.Repeat("a", 64)), 0600); e != nil {
		t.Fatal(e)
	}
	s := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Query().Get("wait") != "10" || r.URL.Query().Get("after") != "0" {
			t.Error("missing cursor or wait")
		}
		w.Write([]byte(`{"events":[],"next_cursor":0}`))
	}))
	defer s.Close()
	a := []string{"read", "-origin", s.URL, "-topic", "family", "-token-file", p, "-wait", "10"}
	if e := run(context.Background(), a, strings.NewReader(""), &bytes.Buffer{}); e == nil {
		t.Fatal("wait accepted without cursor")
	}
	if e := run(context.Background(), append(a, "-after", "0"), strings.NewReader(""), &bytes.Buffer{}); e != nil {
		t.Fatal(e)
	}
}
