package notify

import (
	"encoding/json"
	"testing"
)

func TestGrantedTopicsIsolation(t *testing.T) {
	s := openTest(t, t.TempDir())
	defer s.Close()
	h := s.Handler()
	expect(t, req(h, "GET", "/v1/topics", "", ""), 401)
	expect(t, req(h, "POST", "/v1/topics", writer, ""), 405)
	expect(t, req(h, "GET", "/v1/topics?all=true", writer, ""), 400)
	w := req(h, "GET", "/v1/topics", reader, "")
	expect(t, w, 200)
	var result struct {
		Topics []struct {
			Topic       string
			Read, Write bool
		}
	}
	if err := json.Unmarshal(w.Body.Bytes(), &result); err != nil {
		t.Fatal(err)
	}
	if len(result.Topics) != 1 || result.Topics[0].Topic != "family" || !result.Topics[0].Read || result.Topics[0].Write {
		t.Fatal("incorrect grants")
	}
	w = req(h, "GET", "/v1/topics", writer, "")
	expect(t, w, 200)
	if err := json.Unmarshal(w.Body.Bytes(), &result); err != nil {
		t.Fatal(err)
	}
	if len(result.Topics) != 2 || result.Topics[0].Topic != "family" || result.Topics[1].Topic != "other" || !result.Topics[1].Write {
		t.Fatal("incorrect write grants")
	}
}
