package notify

import (
	"bytes"
	"os"
	"path/filepath"
	"testing"
)

func TestRotateEncryptedCopy(t *testing.T) {
	root := t.TempDir()
	source := filepath.Join(root, "source")
	dest := filepath.Join(root, "rotated")
	oldKey := bytes.Repeat([]byte{1}, 32)
	newKey := bytes.Repeat([]byte{2}, 32)
	cfg := testConfig()
	s, e := OpenWithKey(source, cfg, oldKey)
	if e != nil {
		t.Fatal(e)
	}
	expect(t, req(s.Handler(), "POST", "/v1/topics/family/events", writer, `{"message":"recover me"}`), 201)
	if e = RotateEncryptedCopy(source, dest, cfg, oldKey, newKey); e == nil {
		t.Fatal("active source accepted")
	}
	s.Close()
	p := filepath.Join(source, "events.json")
	original, e := os.ReadFile(p)
	if e != nil {
		t.Fatal(e)
	}
	if e = RotateEncryptedCopy(source, dest, cfg, oldKey, newKey); e != nil {
		t.Fatal(e)
	}
	if e = RotateEncryptedCopy(source, dest, cfg, oldKey, newKey); e == nil {
		t.Fatal("existing destination accepted")
	}
	after, e := os.ReadFile(p)
	if e != nil || !bytes.Equal(original, after) {
		t.Fatal("source changed")
	}
	if s, e := OpenWithKey(dest, cfg, oldKey); e == nil {
		s.Close()
		t.Fatal("old key opened rotated copy")
	}
	s, e = OpenWithKey(dest, cfg, newKey)
	if e != nil {
		t.Fatal(e)
	}
	defer s.Close()
	w := req(s.Handler(), "GET", "/v1/topics/family/events", reader, "")
	expect(t, w, 200)
	if !bytes.Contains(w.Body.Bytes(), []byte("recover me")) {
		t.Fatal("recovery failed")
	}
}
