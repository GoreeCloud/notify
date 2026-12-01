package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"regexp"
	"strconv"
	"strings"
	"time"
)

var topicRE = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$`)
var idempotencyRE = regexp.MustCompile(`^[A-Za-z0-9_-]{16,128}$`)
var tokenRE = regexp.MustCompile(`^[a-f0-9]{64}$`)

func endpoint(origin, topic string) (*url.URL, error) {
	u, e := url.Parse(origin)
	if e != nil || u.Hostname() == "" || u.User != nil || u.RawQuery != "" || u.Fragment != "" || (u.Path != "" && u.Path != "/") || !topicRE.MatchString(topic) {
		return nil, errors.New("invalid origin or topic")
	}
	if u.Scheme != "https" {
		ip := net.ParseIP(u.Hostname())
		if u.Scheme != "http" || ip == nil || !ip.IsLoopback() {
			return nil, errors.New("HTTPS required except numeric loopback")
		}
	}
	u.Path = "/v1/topics/" + topic + "/events"
	return u, nil
}
func credential(path string) (string, error) {
	f, e := os.Open(path)
	if e != nil {
		return "", errors.New("cannot open private token file")
	}
	defer f.Close()
	st, e := f.Stat()
	if e != nil || !st.Mode().IsRegular() || st.Mode().Perm()&0077 != 0 || st.Size() > 128 {
		return "", errors.New("token file must be owner-only, regular and <=128 bytes")
	}
	b, e := io.ReadAll(io.LimitReader(f, 129))
	if e != nil || len(b) > 128 {
		return "", errors.New("cannot read token")
	}
	token := strings.TrimSpace(string(b))
	if !tokenRE.MatchString(token) {
		return "", errors.New("invalid token format")
	}
	return token, nil
}
func run(ctx context.Context, args []string, in io.Reader, out io.Writer) error {
	if len(args) == 0 || (args[0] != "publish" && args[0] != "read") {
		return errors.New("usage: notify publish|read -origin URL -topic NAME -token-file PATH [options]; publish reads message from stdin")
	}
	command := args[0]
	f := flag.NewFlagSet(command, flag.ContinueOnError)
	f.SetOutput(io.Discard)
	origin := f.String("origin", "http://127.0.0.1:8080", "server origin")
	topic := f.String("topic", "", "topic")
	path := f.String("token-file", "", "private token file")
	title := f.String("title", "", "title")
	priority := f.Int("priority", 3, "priority")
	after := f.String("after", "", "cursor")
	limit := f.Int("limit", 50, "page size")
	key := f.String("idempotency-key", "", "optional publish key, 16-128 ASCII letters, digits, underscores or hyphens")
	wait := f.Int("wait", 0, "long poll seconds, 0-10")
	if e := f.Parse(args[1:]); e != nil || f.NArg() != 0 {
		return errors.New("invalid arguments")
	}
	u, e := endpoint(*origin, *topic)
	if e != nil {
		return e
	}
	token, e := credential(*path)
	if e != nil {
		return e
	}
	method := "GET"
	var body io.Reader
	if command == "publish" {
		if *key != "" && !idempotencyRE.MatchString(*key) {
			return errors.New("invalid idempotency key")
		}
		if *wait != 0 || *after != "" || *limit != 50 || *priority < 1 || *priority > 5 || len(*title) > 256 {
			return errors.New("invalid publish options")
		}
		msg, e := io.ReadAll(io.LimitReader(in, 4097))
		if e != nil || len(msg) > 4096 || strings.TrimSpace(string(msg)) == "" {
			return errors.New("invalid message")
		}
		b, e := json.Marshal(map[string]any{"message": string(msg), "title": *title, "priority": *priority})
		if e != nil {
			return errors.New("invalid JSON")
		}
		method = "POST"
		body = bytes.NewReader(b)
	} else {
		if *key != "" {
			return errors.New("idempotency key only applies to publish")
		}
		if *wait < 0 || *wait > 10 || (*wait > 0 && *after == "") || *title != "" || *priority != 3 || *limit < 1 || *limit > 100 {
			return errors.New("invalid read options")
		}
		q := u.Query()
		q.Set("limit", strconv.Itoa(*limit))
		if *wait > 0 {
			q.Set("wait", strconv.Itoa(*wait))
		}
		if *after != "" {
			if _, e := strconv.ParseUint(*after, 10, 64); e != nil {
				return errors.New("invalid cursor")
			}
			q.Set("after", *after)
		}
		u.RawQuery = q.Encode()
	}
	r, e := http.NewRequestWithContext(ctx, method, u.String(), body)
	if e != nil {
		return errors.New("cannot construct request")
	}
	r.Header.Set("Authorization", "Bearer "+token)
	if method == "POST" {
		r.Header.Set("Content-Type", "application/json")
		if *key != "" {
			r.Header.Set("Idempotency-Key", *key)
		}
	}
	tr := http.DefaultTransport.(*http.Transport).Clone()
	tr.Proxy = nil
	defer tr.CloseIdleConnections()
	client := &http.Client{Transport: tr, Timeout: 20 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	resp, e := client.Do(r)
	if e != nil {
		return errors.New("request failed; publish outcome may be uncertain")
	}
	defer resp.Body.Close()
	if (method == "POST" && resp.StatusCode != 201) || (method == "GET" && resp.StatusCode != 200) {
		return fmt.Errorf("server returned HTTP %d; do not automatically retry publishes", resp.StatusCode)
	}
	b, e := io.ReadAll(io.LimitReader(resp.Body, 4<<20+1))
	if e != nil || len(b) > 4<<20 || !json.Valid(b) {
		return errors.New("invalid server response")
	}
	// Compact JSON escapes terminal control characters; never execute message contents.
	var compact bytes.Buffer
	if e := json.Compact(&compact, b); e != nil {
		return errors.New("invalid JSON")
	}
	_, e = fmt.Fprintln(out, compact.String())
	return e
}
func main() {
	if e := run(context.Background(), os.Args[1:], os.Stdin, os.Stdout); e != nil {
		fmt.Fprintln(os.Stderr, e)
		os.Exit(1)
	}
}
