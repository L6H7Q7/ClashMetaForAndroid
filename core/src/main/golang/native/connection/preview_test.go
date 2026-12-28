package connection

import (
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	C "github.com/metacubex/mihomo/constant"
)

func TestPickerNestedManualChoice(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusOK) }))
	defer server.Close()
	fast := newDelayedNode("Test·日本|Fast", 5*time.Millisecond)
	slow := newDelayedNode("Test·香港|Slow", 60*time.Millisecond)
	bad := newFailingNode("Test·美国|Bad")
	sub, _ := newURLTestGroup(t, "sub", []C.Proxy{fast, slow, bad}, server.URL)
	root, _ := newURLTestGroup(t, "root", []C.Proxy{sub, fast, newEmptyProxy()}, server.URL)
	req := Request{Mode: "rule", Rules: []C.Rule{testRule{target: "root"}}, Proxies: map[string]C.Proxy{"root": root}, TestURL: server.URL}
	nodes, err := PreviewNodes(req)
	if err != nil || len(nodes) != 3 {
		t.Fatalf("preview %v: %v", nodes, err)
	}
	req.ManualNode = slow.Name()
	result := Verify(req)
	if !result.OK || result.Checked != 1 || ActiveNode(req) != slow.Name() {
		t.Fatalf("manual result %+v active %s", result, ActiveNode(req))
	}
	for _, name := range []string{bad.Name(), "removed"} {
		req.ManualNode = name
		result = Verify(req)
		if result.OK || result.Checked > 1 || ActiveNode(req) != slow.Name() {
			t.Fatalf("unexpected fallback %+v", result)
		}
	}
}

func TestPickerDirectAndMissing(t *testing.T) {
	if nodes, err := PreviewNodes(Request{Mode: "direct"}); err != nil || len(nodes) != 0 {
		t.Fatal("direct should bypass picker")
	}
	if _, err := PreviewNodes(Request{Mode: "rule"}); err == nil {
		t.Fatal("missing profile must not bypass picker")
	}
	if Verify(Request{Mode: "direct", ManualNode: "removed"}).OK {
		t.Fatal("changed mode must fail")
	}
}
