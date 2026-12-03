package notify

import (
	"bytes"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
	"unicode/utf8"
)

const MaxRetained = 64 // per topic
const MaxTopics = 16
const maxRequest = 8192

var topicPattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$`)
var keyPattern = regexp.MustCompile(`^[A-Za-z0-9_-]{16,128}$`)
var tokenPattern = regexp.MustCompile(`^[a-f0-9]{64}$`)

type Credential struct {
	SHA256 string   `json:"sha256"`
	Read   []string `json:"read"`
	Write  []string `json:"write"`
}
type Config struct {
	Credentials []Credential `json:"credentials"`
	Accounts    []Account    `json:"accounts,omitempty"`
}
type Event struct {
	ID        uint64 `json:"id"`
	Topic     string `json:"topic"`
	Title     string `json:"title"`
	Message   string `json:"message"`
	Priority  int    `json:"priority"`
	CreatedAt string `json:"created_at"`
}
type input struct {
	Title    string `json:"title"`
	Message  string `json:"message"`
	Priority int    `json:"priority"`
}
type topicHistory struct {
	LastID uint64            `json:"last_id"`
	Floor  uint64            `json:"floor"`
	Events []Event           `json:"events"`
	Keys   map[string]uint64 `json:"idempotency_keys,omitempty"`
}
type snapshot struct {
	Version int                     `json:"version"`
	Topics  map[string]topicHistory `json:"topics"`
}
type Server struct {
	mu          sync.Mutex
	dir         string
	lock        *os.File
	state       snapshot
	credentials []Credential
	failed      bool
	inflight    chan struct{}
	changed     map[string]chan struct{}
	waiters     chan struct{}
	auth        *passwordAuth
	storageKey  []byte
}

func strictDecode(r io.Reader, v any) error {
	d := json.NewDecoder(r)
	d.DisallowUnknownFields()
	if err := d.Decode(v); err != nil {
		return err
	}
	if err := d.Decode(new(any)); err != io.EOF {
		return errors.New("trailing JSON")
	}
	return nil
}
func LoadConfig(path string) (Config, error) {
	var c Config
	f, err := os.Open(path)
	if err != nil {
		return c, err
	}
	defer f.Close()
	s, err := f.Stat()
	if err != nil {
		return c, err
	}
	if !s.Mode().IsRegular() || s.Mode().Perm()&0077 != 0 || s.Size() > 65536 {
		return c, errors.New("credential file must be regular, owner-only, and <= 64 KiB")
	}
	if err := strictDecode(io.LimitReader(f, 65537), &c); err != nil {
		return c, errors.New("invalid credential configuration")
	}
	return c, c.validate()
}
func (c Config) validate() error {
	if len(c.Credentials)+len(c.Accounts) < 1 || len(c.Credentials) > 64 || len(c.Accounts) > 32 {
		return errors.New("configure 1 to 64 credentials")
	}
	seen := map[string]bool{}
	for _, cred := range c.Credentials {
		if !tokenPattern.MatchString(cred.SHA256) || seen[cred.SHA256] {
			return errors.New("invalid or duplicate credential digest")
		}
		seen[cred.SHA256] = true
		if len(cred.Read)+len(cred.Write) == 0 || len(cred.Read)+len(cred.Write) > 128 {
			return errors.New("invalid topic grants")
		}
		for _, list := range [][]string{cred.Read, cred.Write} {
			for _, topic := range list {
				if !topicPattern.MatchString(topic) {
					return errors.New("invalid topic grant")
				}
			}
		}
	}
	if err := validateAccounts(c.Accounts); err != nil {
		return err
	}
	if len(configTopics(c)) > MaxTopics {
		return errors.New("too many configured topics")
	}
	return nil
}
func configTopics(c Config) map[string]bool {
	topics := map[string]bool{}
	for _, v := range c.Credentials {
		for _, ls := range [][]string{v.Read, v.Write} {
			for _, t := range ls {
				topics[t] = true
			}
		}
	}
	for _, v := range c.Accounts {
		for _, ls := range [][]string{v.Read, v.Write} {
			for _, t := range ls {
				topics[t] = true
			}
		}
	}
	return topics
}
func validInput(v input) bool {
	return utf8.ValidString(v.Title) && utf8.ValidString(v.Message) && len(v.Title) <= 256 &&
		len(v.Message) <= 4096 && strings.TrimSpace(v.Message) != "" &&
		v.Priority >= 1 && v.Priority <= 5
}
func Open(dir string, config Config) (*Server, error) {
	return OpenWithKey(dir, config, nil)
}
func OpenWithKey(dir string, config Config, key []byte) (*Server, error) {
	if len(key) != 0 && len(key) != 32 {
		return nil, errors.New("storage key must be 32 bytes")
	}
	if err := config.validate(); err != nil {
		return nil, err
	}
	if err := os.MkdirAll(dir, 0700); err != nil {
		return nil, err
	}
	info, err := os.Lstat(dir)
	if err != nil || !info.IsDir() || info.Mode().Perm()&0077 != 0 {
		return nil, errors.New("data directory must be private (0700) and not a symlink")
	}
	lock, err := os.OpenFile(filepath.Join(dir, ".lock"), os.O_CREATE|os.O_RDWR|syscall.O_NOFOLLOW, 0600)
	if err != nil {
		return nil, err
	}
	if err := syscall.Flock(int(lock.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		lock.Close()
		return nil, errors.New("data directory already in use")
	}
	s := &Server{dir: dir, lock: lock, credentials: config.Credentials, state: snapshot{Version: 2, Topics: map[string]topicHistory{}}, inflight: make(chan struct{}, 32), changed: map[string]chan struct{}{}, waiters: make(chan struct{}, 16)}
	s.auth = newPasswordAuth(config.Accounts)
	s.storageKey = append([]byte(nil), key...)
	if err := s.load(); err != nil {
		s.Close()
		return nil, err
	}
	topics := configTopics(config)
	for t := range s.state.Topics {
		topics[t] = true
	}
	if len(topics) > MaxTopics {
		s.Close()
		return nil, errors.New("configured and retained topics exceed capacity")
	}
	for t := range topics {
		s.changed[t] = make(chan struct{})
	}
	return s, nil
}
func (s *Server) Close() error { return s.lock.Close() }
func (s *Server) load() error {
	path := filepath.Join(s.dir, "events.json")
	f, err := os.OpenFile(path, os.O_RDONLY|syscall.O_NOFOLLOW, 0)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Mode().Perm()&0077 != 0 || info.Size() > 32<<20 {
		return errors.New("invalid state file")
	}
	var st snapshot
	raw, err := io.ReadAll(io.LimitReader(f, (32<<20)+1))
	if err != nil || len(raw) > 32<<20 {
		return errors.New("invalid persisted state")
	}
	raw, err = decodeStorage(raw, s.storageKey)
	if err != nil {
		return err
	}
	if err := strictDecode(bytes.NewReader(raw), &st); err != nil {
		return errors.New("invalid persisted state")
	}
	if st.Version != 2 || st.Topics == nil || len(st.Topics) > MaxTopics {
		return errors.New("unsupported or invalid storage version; explicit migration required")
	}
	for topic, h := range st.Topics {
		if !topicPattern.MatchString(topic) || h.Floor > h.LastID || h.LastID-h.Floor != uint64(len(h.Events)) || len(h.Events) > MaxRetained {
			return errors.New("inconsistent topic history")
		}
		for i, e := range h.Events {
			if e.ID != h.Floor+uint64(i)+1 || e.Topic != topic || !validInput(input{e.Title, e.Message, e.Priority}) {
				return errors.New("invalid persisted event")
			}
			if _, err := time.Parse(time.RFC3339Nano, e.CreatedAt); err != nil {
				return errors.New("invalid persisted timestamp")
			}
		}
		if len(h.Keys) > len(h.Events) {
			return errors.New("invalid idempotency records")
		}
		seen := map[uint64]bool{}
		for key, id := range h.Keys {
			if !tokenPattern.MatchString(key) || id <= h.Floor || id > h.LastID || seen[id] {
				return errors.New("invalid idempotency record")
			}
			seen[id] = true
		}
	}
	s.state = st
	return nil
}

// Save a complete bounded snapshot. A failure after rename is ambiguous: fail closed.
func (s *Server) persist(st snapshot) error {
	f, err := os.CreateTemp(s.dir, ".events-*")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	defer f.Close()
	raw, err := json.Marshal(st)
	if err != nil {
		return err
	}
	raw, err = encodeStorage(raw, s.storageKey)
	if err != nil {
		return err
	}
	if len(raw) > 32<<20 {
		return errors.New("snapshot too large")
	}
	if _, err = f.Write(raw); err != nil {
		return err
	}
	if err = f.Sync(); err != nil {
		return err
	}
	if err = f.Close(); err != nil {
		return err
	}
	if err = os.Rename(f.Name(), filepath.Join(s.dir, "events.json")); err != nil {
		return err
	}
	dir, err := os.Open(s.dir)
	if err != nil {
		s.failed = true
		return err
	}
	defer dir.Close()
	if err = dir.Sync(); err != nil {
		s.failed = true
		return err
	}
	return nil
}

// Return only the authenticated credential's explicit grants, never the server-wide topic inventory.
func (s *Server) grantedTopics(w http.ResponseWriter, r *http.Request) {
	if r.URL.RawQuery != "" || r.URL.RawPath != "" {
		fail(w, 400, "unexpected query or path")
		return
	}
	if r.Method != http.MethodGet {
		w.Header().Set("Allow", "GET")
		fail(w, 405, "method not allowed")
		return
	}
	h := r.Header.Values("Authorization")
	if len(h) != 1 {
		w.Header().Set("WWW-Authenticate", "Bearer")
		fail(w, 401, "authentication required")
		return
	}
	token, ok := strings.CutPrefix(h[0], "Bearer ")
	if !ok || !tokenPattern.MatchString(token) {
		w.Header().Set("WWW-Authenticate", "Bearer")
		fail(w, 401, "authentication required")
		return
	}
	sum := sha256.Sum256([]byte(token))
	type grant struct {
		Topic string `json:"topic"`
		Read  bool   `json:"read"`
		Write bool   `json:"write"`
	}
	topics := map[string]grant{}
	found := false
	for _, c := range s.requestCredentials(sum) {
		digest, _ := hex.DecodeString(c.SHA256)
		if subtle.ConstantTimeCompare(sum[:], digest) != 1 {
			continue
		}
		found = true
		for _, t := range c.Read {
			g := topics[t]
			g.Topic = t
			g.Read = true
			topics[t] = g
		}
		for _, t := range c.Write {
			g := topics[t]
			g.Topic = t
			g.Write = true
			topics[t] = g
		}
	}
	if !found {
		w.Header().Set("WWW-Authenticate", "Bearer")
		fail(w, 401, "authentication required")
		return
	}
	result := make([]grant, 0, len(topics))
	for _, g := range topics {
		result = append(result, g)
	}
	sort.Slice(result, func(i, j int) bool { return result[i].Topic < result[j].Topic })
	respond(w, 200, map[string]any{"topics": result})
}
func (s *Server) authorize(r *http.Request, topic string, write bool) (authenticated, allowed bool) {
	h := r.Header.Values("Authorization")
	if len(h) != 1 {
		return false, false
	}
	token, ok := strings.CutPrefix(h[0], "Bearer ")
	if !ok || !tokenPattern.MatchString(token) {
		return false, false
	}
	sum := sha256.Sum256([]byte(token))
	for _, c := range s.requestCredentials(sum) {
		digest, _ := hex.DecodeString(c.SHA256)
		if subtle.ConstantTimeCompare(sum[:], digest) != 1 {
			continue
		}
		authenticated = true
		topics := c.Read
		if write {
			topics = c.Write
		}
		for _, t := range topics {
			if t == topic {
				allowed = true
			}
		}
	}
	return
}
func respond(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}
func fail(w http.ResponseWriter, code int, msg string) {
	respond(w, code, map[string]string{"error": msg})
}
func (s *Server) Handler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		select {
		case s.inflight <- struct{}{}:
			defer func() { <-s.inflight }()
		default:
			fail(w, 503, "busy")
			return
		}
		// Do not redirect malformed paths or expose credentials through URLs.
		if r.URL.Path == "/healthz" && r.Method == http.MethodGet {
			s.mu.Lock()
			defer s.mu.Unlock()
			if s.failed {
				fail(w, 503, "storage unavailable")
				return
			}
			respond(w, 200, map[string]string{"status": "ok"})
			return
		}
		if r.URL.Path == "/v1/session" {
			s.sessionHandler(w, r)
			return
		}
		if r.URL.Path == "/v1/topics" {
			s.grantedTopics(w, r)
			return
		}
		topic, ok := strings.CutPrefix(r.URL.Path, "/v1/topics/")
		topic, suffix := strings.CutSuffix(topic, "/events")
		if !ok || !suffix || !topicPattern.MatchString(topic) || r.URL.RawPath != "" {
			fail(w, 404, "not found")
			return
		}
		if r.Method != http.MethodGet && r.Method != http.MethodPost {
			w.Header().Set("Allow", "GET, POST")
			fail(w, 405, "method not allowed")
			return
		}
		auth, allowed := s.authorize(r, topic, r.Method == http.MethodPost)
		if !auth {
			w.Header().Set("WWW-Authenticate", "Bearer")
			fail(w, 401, "authentication required")
			return
		}
		if !allowed {
			fail(w, 403, "topic access denied")
			return
		}
		if r.Method == http.MethodPost {
			s.publish(w, r, topic)
			return
		}
		s.read(w, r, topic)
	})
}
func (s *Server) publish(w http.ResponseWriter, r *http.Request, topic string) {
	if r.URL.RawQuery != "" {
		fail(w, 400, "unexpected query")
		return
	}
	ct := strings.TrimSpace(strings.Split(r.Header.Get("Content-Type"), ";")[0])
	if ct != "application/json" {
		fail(w, 415, "application/json required")
		return
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxRequest))
	if err != nil {
		fail(w, 413, "request too large or unreadable")
		return
	}
	if !utf8.Valid(raw) {
		fail(w, 400, "invalid UTF-8")
		return
	}
	v := input{Priority: 3}
	if err := strictDecode(bytes.NewReader(raw), &v); err != nil || !validInput(v) {
		fail(w, 400, "invalid event")
		return
	}
	key := ""
	if values := r.Header.Values("Idempotency-Key"); len(values) > 0 {
		if len(values) != 1 || !keyPattern.MatchString(values[0]) {
			fail(w, 400, "invalid idempotency key")
			return
		}
		sum := sha256.Sum256([]byte(r.Header.Get("Authorization") + "\x00" + topic + "\x00" + values[0]))
		key = hex.EncodeToString(sum[:])
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.failed {
		fail(w, 503, "storage unavailable")
		return
	}
	h := s.state.Topics[topic]
	if id, ok := h.Keys[key]; key != "" && ok {
		event := h.Events[id-h.Floor-1]
		if event.Topic != topic || event.Title != v.Title || event.Message != v.Message || event.Priority != v.Priority {
			fail(w, 409, "idempotency key already used with different content")
			return
		}
		w.Header().Set("Idempotency-Replayed", "true")
		respond(w, 201, event)
		return
	}
	if h.LastID == ^uint64(0) {
		fail(w, 503, "topic storage unavailable")
		return
	}
	e := Event{h.LastID + 1, topic, v.Title, v.Message, v.Priority, time.Now().UTC().Format(time.RFC3339Nano)}
	next := topicHistory{LastID: e.ID, Floor: h.Floor, Events: append(append([]Event(nil), h.Events...), e), Keys: map[string]uint64{}}
	if len(next.Events) > MaxRetained {
		next.Events = next.Events[1:]
		next.Floor++
	}
	for k, id := range h.Keys {
		if id > next.Floor {
			next.Keys[k] = id
		}
	}
	if key != "" {
		next.Keys[key] = e.ID
	}
	st := snapshot{Version: 2, Topics: make(map[string]topicHistory, len(s.state.Topics)+1)}
	for t, history := range s.state.Topics {
		st.Topics[t] = history
	}
	st.Topics[topic] = next
	if err := s.persist(st); err != nil {
		fail(w, 503, "storage unavailable; publication outcome may be uncertain")
		return
	}
	s.state = st
	close(s.changed[topic])
	s.changed[topic] = make(chan struct{})
	respond(w, 201, e)
}
func (s *Server) read(w http.ResponseWriter, r *http.Request, topic string) {
	q, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil {
		fail(w, 400, "invalid query")
		return
	}
	for k, vals := range q {
		if (k != "after" && k != "limit" && k != "wait") || len(vals) != 1 {
			fail(w, 400, "invalid query")
			return
		}
	}
	limit := 50
	if q.Has("limit") {
		v, err := strconv.Atoi(q.Get("limit"))
		if err != nil || v < 1 || v > 100 {
			fail(w, 400, "invalid limit")
			return
		}
		limit = v
	}
	var after uint64
	if q.Has("after") {
		v, err := strconv.ParseUint(q.Get("after"), 10, 64)
		if err != nil {
			fail(w, 400, "invalid cursor")
			return
		}
		after = v
	}
	wait := 0
	if q.Has("wait") {
		v, err := strconv.Atoi(q.Get("wait"))
		if err != nil || v < 0 || v > 10 || !q.Has("after") {
			fail(w, 400, "wait requires cursor and must be 0-10 seconds")
			return
		}
		wait = v
	}
	if wait > 0 {
		select {
		case s.waiters <- struct{}{}:
			defer func() { <-s.waiters }()
		default:
			fail(w, 503, "too many waiting subscriptions")
			return
		}
	}
	timer := time.NewTimer(time.Duration(wait) * time.Second)
	defer timer.Stop()
	expired := wait == 0
	for {
		s.mu.Lock()
		if s.failed {
			s.mu.Unlock()
			fail(w, 503, "storage unavailable")
			return
		}
		h := s.state.Topics[topic]
		if q.Has("after") && after < h.Floor {
			floor := h.Floor
			s.mu.Unlock()
			respond(w, 410, map[string]any{"error": "cursor expired", "earliest_cursor": floor})
			return
		}
		if after > h.LastID {
			s.mu.Unlock()
			fail(w, 400, "cursor ahead of server")
			return
		}
		events := make([]Event, 0, limit)
		next := h.LastID
		for _, e := range h.Events {
			if e.ID > after && e.Topic == topic {
				if len(events) == limit {
					next = events[len(events)-1].ID
					break
				}
				events = append(events, e)
			}
		}
		changed := s.changed[topic]
		s.mu.Unlock()
		if len(events) > 0 || expired {
			respond(w, 200, map[string]any{"events": events, "next_cursor": next})
			return
		}
		select {
		case <-r.Context().Done():
			return
		case <-timer.C:
			expired = true
		case <-changed:
		}
	}
}

func DigestToken(token string) (string, error) {
	if !tokenPattern.MatchString(token) {
		return "", fmt.Errorf("token must contain 64 lowercase hexadecimal characters")
	}
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:]), nil
}
