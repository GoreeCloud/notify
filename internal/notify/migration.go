package notify

import (
	"bytes"
	"errors"
	"io"
	"os"
	"path/filepath"
	"syscall"
	"time"
)

type legacySnapshot struct {
	Version int               `json:"version"`
	LastID  uint64            `json:"last_id"`
	Floor   uint64            `json:"floor"`
	Events  []Event           `json:"events"`
	Keys    map[string]uint64 `json:"idempotency_keys,omitempty"`
}

// MigrateLegacyCopy preserves every retained event or refuses the operation.
// It never replaces the original snapshot. Clients must reset old cursors.
func MigrateLegacyCopy(source, destination string, config Config, key []byte) error {
	if len(key) != 0 && len(key) != 32 {
		return errors.New("invalid key")
	}
	if err := config.validate(); err != nil {
		return err
	}
	source, err := filepath.Abs(source)
	if err != nil {
		return err
	}
	destination, err = filepath.Abs(destination)
	if err != nil {
		return err
	}
	if source == destination {
		return errors.New("destination must be new")
	}
	info, err := os.Lstat(source)
	if err != nil || !info.IsDir() || info.Mode().Perm()&0077 != 0 {
		return errors.New("source must be a private directory")
	}
	// Existing v1 server creates this lock. Do not create missing source files.
	lock, err := os.OpenFile(filepath.Join(source, ".lock"), os.O_RDWR|syscall.O_NOFOLLOW, 0)
	if err != nil {
		return err
	}
	defer lock.Close()
	info, err = lock.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Mode().Perm()&0077 != 0 {
		return errors.New("invalid source lock")
	}
	if err = syscall.Flock(int(lock.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		return errors.New("source is active")
	}
	f, err := os.OpenFile(filepath.Join(source, "events.json"), os.O_RDONLY|syscall.O_NOFOLLOW, 0)
	if err != nil {
		return err
	}
	defer f.Close()
	info, err = f.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Mode().Perm()&0077 != 0 || info.Size() > 32<<20 {
		return errors.New("invalid source snapshot")
	}
	raw, err := io.ReadAll(io.LimitReader(f, (32<<20)+1))
	if err != nil || len(raw) > 32<<20 {
		return errors.New("invalid source size")
	}
	raw, err = decodeStorage(raw, key)
	if err != nil {
		return err
	}
	var old legacySnapshot
	if err = strictDecode(bytes.NewReader(raw), &old); err != nil {
		return errors.New("invalid legacy snapshot")
	}
	if old.Version != 1 || old.Floor > old.LastID || old.LastID-old.Floor != uint64(len(old.Events)) || len(old.Events) > 1000 || len(old.Keys) > len(old.Events) {
		return errors.New("invalid legacy history")
	}
	next := snapshot{Version: 2, Topics: map[string]topicHistory{}}
	topics := configTopics(config)
	type reference struct {
		topic string
		id    uint64
	}
	refs := map[uint64]reference{}
	for i, e := range old.Events {
		if e.ID != old.Floor+uint64(i)+1 || !topicPattern.MatchString(e.Topic) || !validInput(input{e.Title, e.Message, e.Priority}) {
			return errors.New("invalid legacy event")
		}
		if _, err := time.Parse(time.RFC3339Nano, e.CreatedAt); err != nil {
			return errors.New("invalid timestamp")
		}
		h := next.Topics[e.Topic]
		if len(h.Events) >= MaxRetained {
			return errors.New("legacy topic exceeds capacity; no events discarded")
		}
		topics[e.Topic] = true
		if len(topics) > MaxTopics {
			return errors.New("legacy topics exceed capacity")
		}
		h.LastID++
		refs[e.ID] = reference{e.Topic, h.LastID}
		e.ID = h.LastID
		h.Events = append(h.Events, e)
		next.Topics[e.Topic] = h
	}
	seen := map[uint64]bool{}
	for k, id := range old.Keys {
		ref, ok := refs[id]
		if !ok || !tokenPattern.MatchString(k) || seen[id] {
			return errors.New("invalid legacy idempotency record")
		}
		seen[id] = true
		h := next.Topics[ref.topic]
		if h.Keys == nil {
			h.Keys = map[string]uint64{}
		}
		h.Keys[k] = ref.id
		next.Topics[ref.topic] = h
	}
	if err = os.Mkdir(destination, 0700); err != nil {
		return errors.New("destination must be new")
	}
	s, err := OpenWithKey(destination, config, key)
	if err != nil {
		return err
	}
	err = s.persist(next)
	closeErr := s.Close()
	if err != nil {
		return err
	}
	if closeErr != nil {
		return closeErr
	}
	restored, err := OpenWithKey(destination, config, key)
	if err != nil {
		return err
	}
	if err = restored.Close(); err != nil {
		return err
	}
	parent, err := os.Open(filepath.Dir(destination))
	if err != nil {
		return err
	}
	defer parent.Close()
	return parent.Sync()
}
