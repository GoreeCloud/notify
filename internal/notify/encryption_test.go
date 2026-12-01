package notify

import (
	"bytes"
	"os"
	"path/filepath"
	"testing"
)

func TestEncryptedHistoryAndRestore(t *testing.T) {
	dir := t.TempDir()
	if e := os.Chmod(dir, 0700); e != nil {
		t.Fatal(e)
	}
	key := bytes.Repeat([]byte{42}, 32)
	s, e := OpenWithKey(dir, testConfig(), key)
	if e != nil {
		t.Fatal(e)
	}
	expect(t, req(s.Handler(), "POST", "/v1/topics/family/events", writer, `{"message":"synthetic-private-notification"}`), 201)
	s.Close()
	p := filepath.Join(dir, "events.json")
	raw, e := os.ReadFile(p)
	if e != nil {
		t.Fatal(e)
	}
	if !bytes.HasPrefix(raw, storageMagic) || bytes.Contains(raw, []byte("synthetic-private-notification")) {
		t.Fatal("plaintext persisted")
	}
	if s, e := Open(dir, testConfig()); e == nil {
		s.Close()
		t.Fatal("missing key accepted")
	}
	if s, e := OpenWithKey(dir, testConfig(), bytes.Repeat([]byte{43}, 32)); e == nil {
		s.Close()
		t.Fatal("wrong key accepted")
	}
	restored := t.TempDir()
	os.Chmod(restored, 0700)
	if e := os.WriteFile(filepath.Join(restored, "events.json"), raw, 0600); e != nil {
		t.Fatal(e)
	}
	s, e = OpenWithKey(restored, testConfig(), key)
	if e != nil {
		t.Fatal(e)
	}
	w := req(s.Handler(), "GET", "/v1/topics/family/events", reader, "")
	expect(t, w, 200)
	if !bytes.Contains(w.Body.Bytes(), []byte("synthetic-private-notification")) {
		t.Fatal("restored message missing")
	}
	s.Close()
	raw[len(raw)-1] ^= 1
	os.WriteFile(p, raw, 0600)
	if s, e := OpenWithKey(dir, testConfig(), key); e == nil {
		s.Close()
		t.Fatal("tampered ciphertext accepted")
	}
}
func TestEncryptionModeAndNonce(t *testing.T) {
	k := bytes.Repeat([]byte{9}, 32)
	raw := []byte("data")
	a, e := encodeStorage(raw, k)
	if e != nil {
		t.Fatal(e)
	}
	b, e := encodeStorage(raw, k)
	if e != nil {
		t.Fatal(e)
	}
	if bytes.Equal(a, b) {
		t.Fatal("nonce reuse")
	}
	if _, e := decodeStorage(raw, k); e == nil {
		t.Fatal("implicit plaintext migration")
	}
}
