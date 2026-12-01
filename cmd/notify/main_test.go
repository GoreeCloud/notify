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

func TestEndpoint(t *testing.T) {
	for _, s := range []string{"http://example.org", "https://user@example.org", "https://example.org/path", "https://example.org?q=x"} {
		if _, e := endpoint(s, "family"); e == nil {
			t.Fatal(s)
		}
	}
	if _, e := endpoint("https://example.org", "../bad"); e == nil {
		t.Fatal("invalid topic")
	}
	if _, e := endpoint("http://127.0.0.1:8080", "family"); e != nil {
		t.Fatal(e)
	}
}
func TestClient(t *testing.T) {
	token := strings.Repeat("a", 64)
	p := filepath.Join(t.TempDir(), "token")
	if e := os.WriteFile(p, []byte(token), 0600); e != nil {
		t.Fatal(e)
	}
	count := 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		count++
		if r.Header.Get("Authorization") != "Bearer "+token {
			t.Error("missing auth")
		}
		if r.Method == "POST" {
			w.WriteHeader(201)
			w.Write([]byte(`{"id":1}`))
			return
		}
		if r.URL.Query().Get("after") != "1" {
			t.Error("cursor not passed")
		}
		w.Write([]byte(`{"events":[],"next_cursor":1}`))
	}))
	defer srv.Close()
	args := []string{"-origin", srv.URL, "-topic", "family", "-token-file", p}
	var out bytes.Buffer
	if e := run(context.Background(), append([]string{"publish"}, args...), strings.NewReader("hello"), &out); e != nil {
		t.Fatal(e)
	}
	if e := run(context.Background(), append(append([]string{"read"}, args...), "-after", "1"), strings.NewReader(""), &out); e != nil {
		t.Fatal(e)
	}
	if count != 2 || !strings.Contains(out.String(), "next_cursor") {
		t.Fatal("unexpected response")
	}
	os.Chmod(p, 0644)
	if e := run(context.Background(), append([]string{"read"}, args...), strings.NewReader(""), &out); e == nil {
		t.Fatal("unsafe credentials")
	}
}
func TestRedirectDenied(t *testing.T) {
	p := filepath.Join(t.TempDir(), "token")
	os.WriteFile(p, []byte(strings.Repeat("a", 64)), 0600)
	target := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { t.Error("redirect followed") }))
	defer target.Close()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { http.Redirect(w, r, target.URL, 302) }))
	defer srv.Close()
	if e := run(context.Background(), []string{"read", "-origin", srv.URL, "-topic", "family", "-token-file", p}, strings.NewReader(""), &bytes.Buffer{}); e == nil {
		t.Fatal("redirect accepted")
	}
}
