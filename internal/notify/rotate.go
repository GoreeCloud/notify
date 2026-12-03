package notify

import (
	"bytes"
	"errors"
	"os"
	"path/filepath"
)

// RotateEncryptedCopy creates a new private directory, never replaces a live
// snapshot, and verifies the re-encrypted state by reopening it.
func RotateEncryptedCopy(source, destination string, config Config, oldKey, newKey []byte) error {
	if len(oldKey) != 32 || len(newKey) != 32 || bytes.Equal(oldKey, newKey) {
		return errors.New("two distinct 32-byte keys required")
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
	info, err := os.Lstat(filepath.Join(source, "events.json"))
	if err != nil || !info.Mode().IsRegular() {
		return errors.New("source snapshot required")
	}
	s, err := OpenWithKey(source, config, oldKey)
	if err != nil {
		return err
	}
	defer s.Close()
	if err = os.Mkdir(destination, 0700); err != nil {
		return errors.New("destination must be a new private directory")
	}
	copyServer, err := OpenWithKey(destination, config, newKey)
	if err != nil {
		return err
	}
	err = copyServer.persist(s.state)
	closeErr := copyServer.Close()
	if err != nil {
		return err
	}
	if closeErr != nil {
		return closeErr
	}
	restored, err := OpenWithKey(destination, config, newKey)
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
