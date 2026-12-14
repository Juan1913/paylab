package merchant

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"paylab/simulator/internal/logx"
	"paylab/simulator/internal/webhook"
)

func setup(t *testing.T) (*httptest.Server, *Receiver, *strings.Builder) {
	t.Helper()
	var sb strings.Builder
	r := NewReceiver(map[string]*Merchant{"1": {ID: "1", WhSec: "lab_whsec_a"}, "2": {ID: "2", WhSec: "lab_whsec_b"}},
		logx.NewWriter("merchantsim", &sb))
	mux := http.NewServeMux()
	r.Register(mux)
	return httptest.NewServer(mux), r, &sb
}

func post(t *testing.T, url, evt, sig string, body string) int {
	t.Helper()
	req, _ := http.NewRequest("POST", url, strings.NewReader(body))
	req.Header.Set("Lab-Event-Id", evt)
	req.Header.Set("Lab-Signature", sig)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, resp.Body)
	return resp.StatusCode
}

func TestReceiver(t *testing.T) {
	ts, r, logs := setup(t)
	defer ts.Close()
	body := `{"id":"evt_1","type":"payment.approved","data":{"session_id":"ses_X","status":"APPROVED"}}`
	now := time.Now().Unix()
	good := webhook.Sign("lab_whsec_a", now, []byte(body))

	if c := post(t, ts.URL+"/webhooks/1", "evt_1", good, body); c != 200 {
		t.Fatalf("ok: %d", c)
	}
	if c := post(t, ts.URL+"/webhooks/1", "evt_1", good, body); c != 409 {
		t.Fatalf("dup: %d", c)
	}
	// otro comercio: mismo evento con su secreto no es duplicado, con el secreto ajeno es 401
	if c := post(t, ts.URL+"/webhooks/2", "evt_1", good, body); c != 401 {
		t.Fatalf("wrong merchant secret: %d", c)
	}
	if c := post(t, ts.URL+"/webhooks/1", "evt_2", webhook.Sign("lab_whsec_a", now, []byte("otro")), body); c != 401 {
		t.Fatalf("bad sig: %d", c)
	}
	// un 401 no consume el event id
	if c := post(t, ts.URL+"/webhooks/1", "evt_2", webhook.Sign("lab_whsec_a", now, []byte(body)), body); c != 200 {
		t.Fatalf("after bad sig: %d", c)
	}
	stale := webhook.Sign("lab_whsec_a", now-400, []byte(body))
	if c := post(t, ts.URL+"/webhooks/1", "evt_3", stale, body); c != 401 {
		t.Fatalf("stale: %d", c)
	}
	if c := post(t, ts.URL+"/webhooks/9", "evt_9", good, body); c != 404 {
		t.Fatalf("unknown merchant: %d", c)
	}
	for _, ev := range []string{"webhook_ok", "webhook_replay", "webhook_bad_signature", "webhook_stale"} {
		if !strings.Contains(logs.String(), `"event":"`+ev+`"`) {
			t.Errorf("missing log %s", ev)
		}
	}
	resp, err := http.Get(ts.URL + "/events?merchant=1&session_id=ses_X")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var out struct {
		Count  int     `json:"count"`
		Events []Event `json:"events"`
	}
	_ = json.NewDecoder(resp.Body).Decode(&out)
	if out.Count != 2 || out.Events[0].Type != "payment.approved" {
		t.Fatalf("events: %+v", out)
	}
	if len(r.Store.List("2", "")) != 0 {
		t.Fatal("merchant 2 should have no events")
	}
}

func TestNormalizeID(t *testing.T) {
	for _, s := range []string{"1", "m1", "merchant1", "Merchant_1", "merchant-1"} {
		if NormalizeID(s) != "1" {
			t.Errorf("%s -> %s", s, NormalizeID(s))
		}
	}
}
