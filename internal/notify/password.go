package notify

import (
	"crypto/pbkdf2"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"errors"
	"net/http"
	"regexp"
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

const passwordRounds = 600000
const sessionTTL = 30 * time.Minute
const sessionLimit = 128

var usernamePattern = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}$`)

type Account struct {
	Username     string   `json:"username"`
	Salt         string   `json:"salt"`
	PasswordHash string   `json:"password_hash"`
	Read         []string `json:"read"`
	Write        []string `json:"write"`
}
type loginSession struct {
	credential Credential
	expires    time.Time
}
type passwordAuth struct {
	accounts    []Account
	mu          sync.Mutex
	sessions    map[[32]byte]loginSession
	nextAttempt time.Time
}

func validPassword(p string) bool { return utf8.ValidString(p) && len(p) >= 12 && len(p) <= 256 }
func HashPassword(password string) (salt, digest string, err error) {
	if !validPassword(password) {
		return "", "", errors.New("invalid password")
	}
	raw := make([]byte, 16)
	if _, err = rand.Read(raw); err != nil {
		return
	}
	h, err := pbkdf2.Key(sha256.New, password, raw, passwordRounds, 32)
	return hex.EncodeToString(raw), hex.EncodeToString(h), err
}
func validateAccounts(accounts []Account) error {
	seen := map[string]bool{}
	for _, a := range accounts {
		salt, e := hex.DecodeString(a.Salt)
		if !usernamePattern.MatchString(a.Username) || seen[a.Username] || e != nil || len(salt) != 16 || !tokenPattern.MatchString(a.PasswordHash) {
			return errors.New("invalid password account")
		}
		seen[a.Username] = true
		if len(a.Read)+len(a.Write) < 1 || len(a.Read)+len(a.Write) > 128 {
			return errors.New("invalid account grants")
		}
		for _, l := range [][]string{a.Read, a.Write} {
			for _, t := range l {
				if !topicPattern.MatchString(t) {
					return errors.New("invalid account topic")
				}
			}
		}
	}
	return nil
}
func newPasswordAuth(accounts []Account) *passwordAuth {
	return &passwordAuth{accounts: accounts, sessions: map[[32]byte]loginSession{}}
}
func (s *Server) requestCredentials(sum [32]byte) []Credential {
	s.auth.mu.Lock()
	session, ok := s.auth.sessions[sum]
	if ok && !time.Now().Before(session.expires) {
		delete(s.auth.sessions, sum)
		ok = false
	}
	s.auth.mu.Unlock()
	if !ok {
		return s.credentials
	}
	return append(append([]Credential(nil), s.credentials...), session.credential)
}
func (s *Server) sessionHandler(w http.ResponseWriter, r *http.Request) {
	if r.URL.RawQuery != "" || r.URL.RawPath != "" {
		fail(w, 400, "unexpected query or path")
		return
	}
	a := s.auth
	if r.Method == http.MethodDelete {
		h := r.Header.Values("Authorization")
		if len(h) != 1 {
			fail(w, 401, "authentication required")
			return
		}
		token, ok := strings.CutPrefix(h[0], "Bearer ")
		if !ok || !tokenPattern.MatchString(token) {
			fail(w, 401, "authentication required")
			return
		}
		sum := sha256.Sum256([]byte(token))
		a.mu.Lock()
		delete(a.sessions, sum)
		a.mu.Unlock()
		respond(w, 200, map[string]string{"status": "revoked"})
		return
	}
	if r.Method != http.MethodPost {
		w.Header().Set("Allow", "POST, DELETE")
		fail(w, 405, "method not allowed")
		return
	}
	if len(a.accounts) == 0 {
		fail(w, 404, "password sessions disabled")
		return
	}
	if len(r.Header.Values("Authorization")) != 1 {
		fail(w, 401, "invalid credentials")
		return
	}
	username, password, ok := r.BasicAuth()
	if !ok || !usernamePattern.MatchString(username) || !validPassword(password) {
		fail(w, 401, "invalid credentials")
		return
	}
	// Global throttle works behind a proxy without trusting forwarded IP headers.
	a.mu.Lock()
	now := time.Now()
	if now.Before(a.nextAttempt) {
		a.mu.Unlock()
		w.Header().Set("Retry-After", "2")
		fail(w, 429, "login throttled")
		return
	}
	a.nextAttempt = now.Add(2 * time.Second)
	a.mu.Unlock()
	var account Account
	found := false
	for _, v := range a.accounts {
		if v.Username == username {
			account = v
			found = true
			break
		}
	}
	salt := make([]byte, 16)
	expected := make([]byte, 32)
	if found {
		salt, _ = hex.DecodeString(account.Salt)
		expected, _ = hex.DecodeString(account.PasswordHash)
	}
	actual, err := pbkdf2.Key(sha256.New, password, salt, passwordRounds, 32)
	if err != nil || subtle.ConstantTimeCompare(actual, expected) != 1 || !found {
		fail(w, 401, "invalid credentials")
		return
	}
	raw := make([]byte, 32)
	if _, err := rand.Read(raw); err != nil {
		fail(w, 503, "session unavailable")
		return
	}
	token := hex.EncodeToString(raw)
	sum := sha256.Sum256([]byte(token))
	expires := time.Now().Add(sessionTTL)
	a.mu.Lock()
	defer a.mu.Unlock()
	for k, v := range a.sessions {
		if !time.Now().Before(v.expires) {
			delete(a.sessions, k)
		}
	}
	if len(a.sessions) >= sessionLimit {
		fail(w, 503, "session capacity reached")
		return
	}
	a.sessions[sum] = loginSession{Credential{SHA256: hex.EncodeToString(sum[:]), Read: account.Read, Write: account.Write}, expires}
	respond(w, 201, map[string]any{"token": token, "expires_at": expires.UTC().Format(time.RFC3339Nano)})
}
