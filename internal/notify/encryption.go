package notify

import (
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"io"
	"os"
	"strings"
	"syscall"
)

var storageMagic = []byte("GCNOTIFY-AES256-GCM-v1\x00")

func LoadStorageKey(path string) ([]byte, error) {
	f, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW, 0)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil || !st.Mode().IsRegular() || st.Mode().Perm()&0077 != 0 || st.Size() > 128 {
		return nil, errors.New("invalid private storage key file")
	}
	raw, err := io.ReadAll(io.LimitReader(f, 129))
	if err != nil {
		return nil, err
	}
	value := strings.TrimSpace(string(raw))
	if !tokenPattern.MatchString(value) {
		return nil, errors.New("invalid storage key format")
	}
	return hex.DecodeString(value)
}
func storageCipher(key []byte) (cipher.AEAD, error) {
	b, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	return cipher.NewGCM(b)
}
func encodeStorage(raw, key []byte) ([]byte, error) {
	if len(key) == 0 {
		return raw, nil
	}
	a, err := storageCipher(key)
	if err != nil {
		return nil, err
	}
	nonce := make([]byte, a.NonceSize())
	if _, err = rand.Read(nonce); err != nil {
		return nil, err
	}
	out := append(append([]byte(nil), storageMagic...), nonce...)
	return a.Seal(out, nonce, raw, storageMagic), nil
}
func decodeStorage(raw, key []byte) ([]byte, error) {
	encrypted := bytes.HasPrefix(raw, storageMagic)
	if !encrypted && len(key) == 0 {
		return raw, nil
	}
	if !encrypted || len(key) == 0 {
		return nil, errors.New("storage encryption mode mismatch; no implicit migration")
	}
	a, err := storageCipher(key)
	if err != nil {
		return nil, err
	}
	rest := raw[len(storageMagic):]
	if len(rest) < a.NonceSize()+a.Overhead() {
		return nil, errors.New("invalid encrypted snapshot")
	}
	plain, err := a.Open(nil, rest[:a.NonceSize()], rest[a.NonceSize():], storageMagic)
	if err != nil {
		return nil, errors.New("encrypted snapshot authentication failed")
	}
	return plain, nil
}
