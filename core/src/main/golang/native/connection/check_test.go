package connection

import (
	"context"
	"errors"
	"math"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/adapter/outbound"
	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/common/utils"
	C "github.com/metacubex/mihomo/constant"
	P "github.com/metacubex/mihomo/constant/provider"
)

// ---------------------------------------------------------------------------
// 测试桩：真实组 + 真实 Direct 适配器，只把目标地址指向本地 httptest。
// ---------------------------------------------------------------------------

type testProvider struct {
	P.ProxyProvider

	name    string
	proxies []C.Proxy
}

func (p *testProvider) Name() string               { return p.name }
func (p *testProvider) Version() uint32            { return 1 }
func (p *testProvider) Touch()                     {}
func (p *testProvider) HealthCheck()               {}
func (p *testProvider) HealthCheckURL() string     { return TestURL }
func (p *testProvider) Proxies() []C.Proxy         { return p.proxies }
func (p *testProvider) Count() int                 { return len(p.proxies) }
func (p *testProvider) VehicleType() P.VehicleType { return P.HTTP }
func (p *testProvider) RegisterHealthCheckTask(string, utils.IntRanges[uint16], string, uint) {
}

type testRule struct {
	target string
}

func (r testRule) RuleType() C.RuleType                                { return C.MATCH }
func (r testRule) Match(*C.Metadata, C.RuleMatchHelper) (bool, string) { return true, "" }
func (r testRule) Adapter() string                                     { return r.target }
func (r testRule) Payload() string                                     { return "" }
func (r testRule) ProviderNames() []string                             { return nil }

// testNodeAdapter 是「看起来像订阅节点、实际直连本地服务器」的适配器。
// Type() 必须不是 Direct，否则会被 isTestableNode 当成内建目标跳过；
// delay/fail 用于模拟不同的 RTT 与不可达节点。
type testNodeAdapter struct {
	C.ProxyAdapter
	delay time.Duration
	fail  bool
}

func (n testNodeAdapter) Type() C.AdapterType { return C.Shadowsocks }

func (n testNodeAdapter) DialContext(ctx context.Context, metadata *C.Metadata) (C.Conn, error) {
	if n.fail {
		return nil, errors.New("simulated unreachable")
	}
	if n.delay > 0 {
		select {
		case <-time.After(n.delay):
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
	return n.ProxyAdapter.DialContext(ctx, metadata)
}

func newTestNode(name string) C.Proxy {
	direct := outbound.NewDirectWithOption(outbound.DirectOption{Name: name})
	return adapter.NewProxy(testNodeAdapter{ProxyAdapter: direct})
}

func newDelayedNode(name string, delay time.Duration) C.Proxy {
	direct := outbound.NewDirectWithOption(outbound.DirectOption{Name: name})
	return adapter.NewProxy(testNodeAdapter{ProxyAdapter: direct, delay: delay})
}

func newFailingNode(name string) C.Proxy {
	direct := outbound.NewDirectWithOption(outbound.DirectOption{Name: name})
	return adapter.NewProxy(testNodeAdapter{ProxyAdapter: direct, fail: true})
}

func newEmptyProxy() C.Proxy {
	return adapter.NewProxy(outbound.NewDirect())
}

func newURLTestGroup(t *testing.T, name string, members []C.Proxy, groupURL string) (C.Proxy, *outboundgroup.URLTest) {
	t.Helper()
	provider := &testProvider{name: name + "-provider", proxies: members}
	group, err := outboundgroup.NewURLTest(
		outboundgroup.GroupCommonOption{Name: name, URL: groupURL, ExpectedStatus: "200", TestTimeout: 3000},
		outboundgroup.URLTestOption{},
		newEmptyProxy(),
		[]P.ProxyProvider{provider},
	)
	if err != nil {
		t.Fatalf("create url-test group: %v", err)
	}
	return adapter.NewProxy(group), group
}

// regionMember 复刻 config.regionAvailability 的存活判定：组内有任意节点
// 在本次检测地址上通过，组才算可用。这样 Fallback 才能按地区顺序跳过
// 全部失败的首选地区。
type regionMember struct {
	C.Proxy
	group *outboundgroup.URLTest
}

func (m regionMember) AliveForTestUrl(url string) bool {
	if m.group == nil {
		return true
	}
	for _, node := range m.group.Proxies() {
		if node.Type() != C.Compatible && node.LastDelayForTestUrl(url) < math.MaxUint16 {
			return true
		}
	}
	return false
}

func TestVerifyAcceptsOnlyHTTP200(t *testing.T) {
	cases := []struct {
		name   string
		status int
		wantOK bool
	}{
		{"200", http.StatusOK, true},
		{"204", http.StatusNoContent, false},
		{"302", http.StatusFound, false},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			server := httptest.NewServer(http.HandlerFunc(func(writer http.ResponseWriter, _ *http.Request) {
				writer.WriteHeader(tc.status)
			}))
			defer server.Close()

			node := newTestNode("Test·日本|A")
			testURL := server.URL + "/compliance/cookie_requirements"
			group, _ := newURLTestGroup(t, "TestGroup", []C.Proxy{node}, testURL)

			result := Verify(Request{
				Mode:    "rule",
				Rules:   []C.Rule{testRule{target: "TestGroup"}},
				Proxies: map[string]C.Proxy{"TestGroup": group},
				TestURL: testURL,
				Timeout: time.Second,
			})

			if result.OK != tc.wantOK {
				t.Fatalf("status %d: ok=%v, want %v (reason=%q delay=%d checked=%d)",
					tc.status, result.OK, tc.wantOK, result.Reason, result.Delay, result.Checked)
			}
			if tc.wantOK && result.Node != "Test·日本|A" {
				t.Fatalf("unexpected node: %q", result.Node)
			}
			if !tc.wantOK && !strings.Contains(result.Reason, "HTTP 200") {
				t.Fatalf("failure reason should mention HTTP 200: %q", result.Reason)
			}
		})
	}
}

func TestVerifyRejectsTimeout(t *testing.T) {
	release := make(chan struct{})
	server := httptest.NewServer(http.HandlerFunc(func(writer http.ResponseWriter, _ *http.Request) {
		<-release
		writer.WriteHeader(http.StatusOK)
	}))
	defer func() {
		close(release)
		server.Close()
	}()

	node := newTestNode("Test·日本|Slow")
	testURL := server.URL + "/compliance/cookie_requirements"
	group, _ := newURLTestGroup(t, "TestGroup", []C.Proxy{node}, testURL)

	result := Verify(Request{
		Mode:    "rule",
		Rules:   []C.Rule{testRule{target: "TestGroup"}},
		Proxies: map[string]C.Proxy{"TestGroup": group},
		TestURL: testURL,
		Timeout: 200 * time.Millisecond,
	})
	if result.OK {
		t.Fatalf("timeout must not pass: %+v", result)
	}
	if !strings.Contains(result.Reason, "HTTP 200") {
		t.Fatalf("unexpected reason: %q", result.Reason)
	}
}

func TestMeasureIgnoresStaleHistory(t *testing.T) {
	status := http.StatusOK
	server := httptest.NewServer(http.HandlerFunc(func(writer http.ResponseWriter, _ *http.Request) {
		writer.WriteHeader(status)
	}))
	defer server.Close()
	url := server.URL + "/compliance/cookie_requirements"

	node := newTestNode("Test·日本|Stale")

	firstCtx, firstCancel := context.WithTimeout(context.Background(), time.Second)
	first, ok := measure(firstCtx, node, url, time.Second)
	firstCancel()
	if !ok || first == 0 {
		t.Fatalf("first probe should pass: delay=%d ok=%v", first, ok)
	}

	// 同一个地址改成返回 204：旧的 200 结果仍在历史里，但这次必须判定失败。
	status = http.StatusNoContent
	secondCtx, secondCancel := context.WithTimeout(context.Background(), time.Second)
	_, secondOK := measure(secondCtx, node, url, time.Second)
	secondCancel()
	if secondOK {
		t.Fatal("a previous 200 result must not make a later 204 probe pass")
	}
}

func TestVerifyPrefersFirstRegion(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(writer http.ResponseWriter, _ *http.Request) {
		writer.WriteHeader(http.StatusOK)
	}))
	defer server.Close()

	// 日本节点 120ms，美国节点 20ms；偏好日本在前就必须选日本，而不是更快
	// 的美国节点。
	japanNode := newDelayedNode("Test·日本|A", 120*time.Millisecond)
	usNode := newDelayedNode("Test·美国|A", 20*time.Millisecond)
	testURL := server.URL + "/compliance/cookie_requirements"
	root, japanGroup, _ := newRegionLayout(t, []C.Proxy{japanNode}, []C.Proxy{usNode}, []C.Proxy{japanNode, usNode}, testURL)

	result := Verify(Request{
		Mode:        "rule",
		Rules:       []C.Rule{testRule{target: root.Name()}},
		Proxies:     map[string]C.Proxy{root.Name(): root},
		Preferences: []string{"日本", "美国"},
		TestURL:     testURL,
		Timeout:     time.Second,
	})

	if !result.OK {
		t.Fatalf("expected ok, got %+v", result)
	}
	if result.Node != "Test·日本|A" {
		t.Fatalf("must pick Japan first, got %q", result.Node)
	}
	if !strings.Contains(result.Group, "日本") {
		t.Fatalf("group should be the Japan group, got %q", result.Group)
	}
	if japanGroup.Now() != "Test·日本|A" {
		t.Fatalf("japan group selection = %q", japanGroup.Now())
	}
}

func TestActiveNodeFollowsModeAfterRegionVerification(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(writer http.ResponseWriter, _ *http.Request) {
		writer.WriteHeader(http.StatusOK)
	}))
	defer server.Close()

	japan := newTestNode("Test·日本|大阪")
	us := newTestNode("Test·美国|A")
	root, _, _ := newRegionLayout(t, []C.Proxy{japan}, []C.Proxy{us}, []C.Proxy{japan, us}, server.URL)
	global, _ := newURLTestGroup(t, "GLOBAL", []C.Proxy{japan}, server.URL)
	request := Request{
		Mode:        "rule",
		Rules:       []C.Rule{testRule{target: root.Name()}},
		Proxies:     map[string]C.Proxy{root.Name(): root, "GLOBAL": global},
		Preferences: []string{"美国"},
		TestURL:     server.URL,
	}
	if result := Verify(request); !result.OK || result.Node != us.Name() {
		t.Fatalf("expected US node after verification, got %+v", result)
	}

	for _, test := range []struct{ mode, want string }{
		{mode: "rule", want: us.Name()},
		{mode: "global", want: japan.Name()},
		{mode: "direct", want: ""},
		{mode: "rule", want: us.Name()},
	} {
		request.Mode = test.mode
		if got := ActiveNode(request); got != test.want {
			t.Errorf("%s mode: ActiveNode = %q, want %q", test.mode, got, test.want)
		}
	}
	request.Rules = nil
	if got := ActiveNode(request); got != japan.Name() {
		t.Errorf("rule mode without MATCH: ActiveNode = %q, want %q", got, japan.Name())
	}
}

func TestVerifyDoesNotFallThroughFailedRegion(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(writer http.ResponseWriter, _ *http.Request) {
		writer.WriteHeader(http.StatusOK)
	}))
	defer server.Close()

	// 日本节点直接连不上；美国节点正常。
	japanNode := newFailingNode("Test·日本|Broken")
	usNode := newTestNode("Test·美国|Good")
	testURL := server.URL + "/compliance/cookie_requirements"
	root, _, _ := newRegionLayout(t, []C.Proxy{japanNode}, []C.Proxy{usNode}, []C.Proxy{japanNode, usNode}, testURL)

	result := Verify(Request{
		Mode:        "rule",
		Rules:       []C.Rule{testRule{target: root.Name()}},
		Proxies:     map[string]C.Proxy{root.Name(): root},
		Preferences: []string{"日本", "美国"},
		TestURL:     testURL,
		Timeout:     time.Second,
	})
	if result.OK || result.Node != "" || result.Checked != 1 {
		t.Fatalf("expected only the preferred region to be tested and no selection, got %+v", result)
	}
	if japanNode.LastDelayForTestUrl(result.TestURL) != math.MaxUint16 {
		t.Fatal("the failed Japan node must not be reported as alive")
	}
}

func TestVerifyWithoutPreferencesPicksFastest(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(writer http.ResponseWriter, _ *http.Request) {
		writer.WriteHeader(http.StatusOK)
	}))
	defer server.Close()

	slowNode := newDelayedNode("Test·德国|Slow", 100*time.Millisecond)
	fastNode := newDelayedNode("Test·德国|Fast", 10*time.Millisecond)
	testURL := server.URL + "/compliance/cookie_requirements"
	group, _ := newURLTestGroup(t, "AutoSelect", []C.Proxy{slowNode, fastNode}, testURL)

	result := Verify(Request{
		Mode:    "rule",
		Rules:   []C.Rule{testRule{target: "AutoSelect"}},
		Proxies: map[string]C.Proxy{"AutoSelect": group},
		TestURL: testURL,
		Timeout: time.Second,
	})
	if !result.OK {
		t.Fatalf("expected ok, got %+v", result)
	}
	if result.Node != "Test·德国|Fast" {
		t.Fatalf("expected the faster node, got %q", result.Node)
	}
	if result.Group != "AutoSelect" {
		t.Fatalf("unexpected group: %q", result.Group)
	}
}

func TestVerifyAllCandidatesFail(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(writer http.ResponseWriter, _ *http.Request) {
		writer.WriteHeader(http.StatusNoContent)
	}))
	defer server.Close()

	nodeA := newTestNode("Test·日本|A")
	nodeB := newTestNode("Test·美国|B")
	testURL := server.URL + "/compliance/cookie_requirements"
	root, _, _ := newRegionLayout(t, []C.Proxy{nodeA}, []C.Proxy{nodeB}, []C.Proxy{nodeA, nodeB}, testURL)

	result := Verify(Request{
		Mode:        "rule",
		Rules:       []C.Rule{testRule{target: root.Name()}},
		Proxies:     map[string]C.Proxy{root.Name(): root},
		Preferences: []string{"日本", "美国"},
		TestURL:     testURL,
		Timeout:     time.Second,
	})
	if result.OK {
		t.Fatalf("all candidates returning 204 must fail: %+v", result)
	}
	if result.Checked == 0 || result.Passed != 0 {
		t.Fatalf("unexpected counters: %+v", result)
	}
	if result.Reason == "" {
		t.Fatal("failure reason must be present")
	}
}

func TestVerifyDirectModePreservesBehaviour(t *testing.T) {
	result := Verify(Request{Mode: "direct"})
	if !result.OK || result.Node != "DIRECT" {
		t.Fatalf("direct mode should short-circuit: %+v", result)
	}
}

// MATCH,DIRECT 是常见的「分流全直连」写法，不经过节点，不能被连接验证拦住。
func TestVerifyDirectDefaultPassesThrough(t *testing.T) {
	result := Verify(Request{
		Mode:    "rule",
		Rules:   []C.Rule{testRule{target: "DIRECT"}},
		Proxies: map[string]C.Proxy{"DIRECT": newEmptyProxy()},
	})
	if !result.OK || result.Node != "DIRECT" {
		t.Fatalf("MATCH,DIRECT should pass through: %+v", result)
	}
}

// newRegionLayout 构造与 process.go 相同的两层结构：
// Fallback(地区优选) -> [URLTest(日本), URLTest(美国), URLTest(自动选择)]
func newRegionLayout(t *testing.T, japan, us, all []C.Proxy, groupURL string) (C.Proxy, *outboundgroup.URLTest, *outboundgroup.URLTest) {
	t.Helper()
	japanProxy, japanGroup := newURLTestGroup(t, RegionGroupName+RegionSeparator+"日本", japan, groupURL)
	usProxy, usGroup := newURLTestGroup(t, RegionGroupName+RegionSeparator+"美国", us, groupURL)
	autoProxy, _ := newURLTestGroup(t, RegionGroupName+RegionSeparator+"自动选择", all, groupURL)

	members := []C.Proxy{
		regionMember{Proxy: japanProxy, group: japanGroup},
		regionMember{Proxy: usProxy, group: usGroup},
		regionMember{Proxy: autoProxy},
	}
	provider := &testProvider{name: "region-provider", proxies: members}
	fallback, err := outboundgroup.NewFallback(
		outboundgroup.GroupCommonOption{Name: RegionGroupName, URL: groupURL, ExpectedStatus: "200", TestTimeout: 3000},
		outboundgroup.FallbackOption{},
		newEmptyProxy(),
		[]P.ProxyProvider{provider},
	)
	if err != nil {
		t.Fatalf("create fallback: %v", err)
	}
	return adapter.NewProxy(fallback), japanGroup, usGroup
}

func TestStartupRankingAndSwitchStayInsidePreferredRegion(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusOK) }))
	defer server.Close()
	fast := newDelayedNode("JP-fast", 10*time.Millisecond)
	slow := newDelayedNode("JP-slow", 120*time.Millisecond)
	outside := newTestNode("US")
	root, _, _ := newRegionLayout(t, []C.Proxy{slow, fast}, []C.Proxy{outside}, []C.Proxy{outside}, server.URL)
	req := Request{Mode: "rule", Rules: []C.Rule{testRule{target: root.Name()}}, Proxies: map[string]C.Proxy{root.Name(): root}, Preferences: []string{"日本"}, TestURL: server.URL}
	result := Verify(req)
	if !result.OK || len(result.Ranked) != 2 || result.Ranked[0].Name != fast.Name() || result.Ranked[1].Name != slow.Name() {
		t.Fatalf("invalid ranked result: %+v", result)
	}
	if _, err := SelectRanked(req, fast.Name(), slow.Name()); err != nil || ActiveNode(req) != slow.Name() {
		t.Fatalf("fallback not applied: %v", err)
	}
	if _, err := SelectRanked(req, slow.Name(), outside.Name()); err == nil || ActiveNode(req) != slow.Name() {
		t.Fatal("allowed out-of-region switch")
	}
	if _, err := SelectRanked(req, fast.Name(), fast.Name()); err == nil {
		t.Fatal("ignored changed route")
	}
	if _, err := SelectRanked(req, slow.Name(), fast.Name()); err != nil || ActiveNode(req) != fast.Name() {
		t.Fatalf("could not return to fastest: %v", err)
	}
}
