package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/GoreeCloud/notify/internal/notify"
)

func main() {
	if len(os.Args) > 1 && os.Args[1] == "rotate-key-copy" {
		f := flag.NewFlagSet("rotate-key-copy", flag.ExitOnError)
		source := f.String("source", "", "stopped encrypted source directory")
		destination := f.String("destination", "", "new isolated destination directory")
		config := f.String("config", "", "private configuration file")
		oldPath := f.String("old-key-file", "", "private old key file")
		newPath := f.String("new-key-file", "", "private new key file")
		f.Parse(os.Args[2:])
		if f.NArg() != 0 || *source == "" || *destination == "" || *config == "" || *oldPath == "" || *newPath == "" {
			log.Fatal("all five path flags required")
		}
		c, err := notify.LoadConfig(*config)
		if err != nil {
			log.Fatal("invalid configuration")
		}
		oldKey, err := notify.LoadStorageKey(*oldPath)
		if err != nil {
			log.Fatal("invalid old key file")
		}
		newKey, err := notify.LoadStorageKey(*newPath)
		if err != nil {
			log.Fatal("invalid new key file")
		}
		if err := notify.RotateEncryptedCopy(*source, *destination, c, oldKey, newKey); err != nil {
			log.Fatal("rotation copy failed; source preserved; inspect destination before reuse")
		}
		fmt.Println("Verified re-encrypted copy; source retained")
		return
	}
	if len(os.Args) > 1 && os.Args[1] == "migrate-v1-copy" {
		f := flag.NewFlagSet("migrate-v1-copy", flag.ExitOnError)
		source := f.String("source", "", "stopped legacy source directory")
		dest := f.String("destination", "", "new private destination")
		cfg := f.String("config", "", "private credential configuration")
		keyPath := f.String("storage-key-file", "", "existing private storage key file, if encrypted")
		f.Parse(os.Args[2:])
		if f.NArg() != 0 || *source == "" || *dest == "" || *cfg == "" {
			log.Fatal("source, destination and config required")
		}
		c, err := notify.LoadConfig(*cfg)
		if err != nil {
			log.Fatal("invalid config")
		}
		var key []byte
		if *keyPath != "" {
			key, err = notify.LoadStorageKey(*keyPath)
			if err != nil {
				log.Fatal("invalid storage key file")
			}
		}
		if err = notify.MigrateLegacyCopy(*source, *dest, c, key); err != nil {
			log.Fatal("migration refused or failed; original snapshot retained; inspect destination")
		}
		fmt.Println("Verified migrated copy; reset all clients' cursors before using it")
		return
	}
	if len(os.Args) == 2 && os.Args[1] == "hash-password" {
		// Read from stdin, never arguments or environment. Use a private input source.
		raw, err := io.ReadAll(io.LimitReader(os.Stdin, 1025))
		if err != nil || len(raw) > 1024 {
			log.Fatal("invalid password input")
		}
		password := strings.TrimSuffix(strings.TrimSuffix(string(raw), "\n"), "\r")
		salt, digest, err := notify.HashPassword(password)
		if err != nil {
			log.Fatal("password must contain 12-256 UTF-8 bytes")
		}
		fmt.Printf("Salt: %s\nPBKDF2-SHA256: %s\n", salt, digest)
		return
	}
	if len(os.Args) == 2 && os.Args[1] == "generate-token" {
		b := make([]byte, 32)
		if _, err := rand.Read(b); err != nil {
			log.Fatal("random generator failed")
		}
		token := hex.EncodeToString(b)
		digest, _ := notify.DigestToken(token)
		fmt.Printf("Token (save privately; never commit): %s\nSHA-256 (credential configuration): %s\n", token, digest)
		return
	}
	addr := flag.String("listen", "127.0.0.1:8080", "loopback HTTP listen address")
	dir := flag.String("data", "./data", "private data directory")
	config := flag.String("config", "", "path to owner-only credential configuration (required)")
	keyFile := flag.String("storage-key-file", "", "owner-only file with 64 lowercase hexadecimal characters")
	flag.Parse()
	if *config == "" {
		log.Fatal("credential configuration required")
	}
	host, _, err := net.SplitHostPort(*addr)
	if err != nil {
		log.Fatal("invalid listen address")
	}
	ip := net.ParseIP(host)
	if ip == nil || !ip.IsLoopback() {
		log.Fatal("preview only permits numeric loopback addresses; terminate TLS separately")
	}
	c, err := notify.LoadConfig(*config)
	if err != nil {
		log.Fatal("credential configuration unavailable or invalid")
	}
	var key []byte
	if *keyFile != "" {
		key, err = notify.LoadStorageKey(*keyFile)
		if err != nil {
			log.Fatal("storage key unavailable or invalid")
		}
	}
	s, err := notify.OpenWithKey(*dir, c, key)
	if err != nil {
		log.Fatal("could not open private notification storage")
	}
	defer s.Close()
	server := &http.Server{Addr: *addr, Handler: s.Handler(), ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 10 * time.Second, WriteTimeout: 15 * time.Second, IdleTimeout: 30 * time.Second, MaxHeaderBytes: 8192}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	go func() {
		<-ctx.Done()
		c, cancel := context.WithTimeout(context.Background(), 20*time.Second)
		defer cancel()
		if err := server.Shutdown(c); err != nil {
			_ = server.Close()
		}
	}()
	log.Printf("Notify development server listening on %s", *addr)
	if err := server.ListenAndServe(); err != nil && err != http.ErrServerClosed {
		log.Fatal("HTTP server stopped unexpectedly")
	}
}
