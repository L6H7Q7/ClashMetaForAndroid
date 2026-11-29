package config

import (
	"math"
	"reflect"
	"testing"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
)

type measuredRegionNode struct {
	C.Proxy
	delay  uint16
	tested bool
}

func (p *measuredRegionNode) AliveForTestUrl(string) bool {
	return p.tested && p.delay < math.MaxUint16
}
func (p *measuredRegionNode) LastDelayForTestUrl(string) uint16 {
	if !p.tested {
		return math.MaxUint16
	}
	return p.delay
}
func (p *measuredRegionNode) ExtraDelayHistories() map[string]C.ProxyState {
	if !p.tested {
		return nil
	}
	return map[string]C.ProxyState{"": {History: []C.DelayHistory{{Delay: p.delay}}}}
}

func TestRegionPreferenceRouting(t *testing.T) {
	const (
		japanSlow = "Test·日本|Slow"
		japanFast = "Test·日本|Fast"
		usFast    = "Test·美国|Fast"
		germany   = "Test·德国|Fast"
		singapore = "Test·新加坡|Slow"
		original  = "原订阅策略"
	)
	raw := config.DefaultRawConfig()
	raw.Proxy = []map[string]any{
		{"type": "direct", "name": usFast},
		{"type": "direct", "name": japanSlow},
		{"type": "direct", "name": japanFast},
		{"type": "direct", "name": germany},
		{"type": "direct", "name": singapore},
	}
	raw.ProxyGroup = []map[string]any{
		{"type": "select", "name": original, "proxies": []string{"DIRECT"}},
	}
	raw.Rule = []string{"DOMAIN,internal.example,DIRECT", "MATCH," + original}

	regions := parseRegionFilter("日本、香港, 美国,日本,unknown")
	if !reflect.DeepEqual(regions, []string{"日本", "香港", "美国"}) {
		t.Fatalf("unexpected region order: %v", regions)
	}
	applyRegionPreference(raw, regions)
	wantRules := []string{"DOMAIN,internal.example,DIRECT", "MATCH," + regionPreferredGroupName}
	if !reflect.DeepEqual(raw.Rule, wantRules) {
		t.Fatalf("unexpected routing rules: %v", raw.Rule)
	}

	parsed, err := Parse(raw)
	if err != nil {
		t.Fatal(err)
	}
	root := parsed.Proxies[regionPreferredGroupName].Adapter().(*outboundgroup.Fallback)
	global := parsed.Proxies["GLOBAL"].Adapter().(globalRegionGroup)
	if global.Now() != regionPreferredGroupName {
		t.Fatalf("global route = %q, want %q", global.Now(), regionPreferredGroupName)
	}
	rootMembers := root.Proxies()
	if len(rootMembers) != 3 {
		t.Fatalf("wanted Japan, the US and the unrestricted speed test, got %d entries", len(rootMembers))
	}
	probes := map[string][]*measuredRegionNode{}
	delays := map[string]uint16{japanSlow: 180, japanFast: 100, usFast: 40, germany: 20, singapore: 150}
	for _, member := range rootMembers {
		nodes := member.Adapter().(*outboundgroup.URLTest).Proxies()
		for index, node := range nodes {
			probe := &measuredRegionNode{Proxy: node, delay: delays[node.Name()], tested: true}
			probes[node.Name()] = append(probes[node.Name()], probe)
			nodes[index] = probe
		}
	}

	assertRoute := func(groupName, nodeName string) {
		t.Helper()
		current := root.Unwrap(nil, false)
		if current.Name() != groupName {
			t.Fatalf("route = %q, want %q", current.Name(), groupName)
		}
		if nodeName != "" {
			if node := current.Adapter().(outboundgroup.ProxyGroup).Now(); node != nodeName {
				t.Fatalf("fastest in %q = %q, want %q", groupName, node, nodeName)
			}
		}
	}
	for _, probe := range probes[japanFast] {
		probe.tested = false
	}
	if preferredStartupReady(rootMembers, "") {
		t.Fatal("startup must wait for untested nodes in the highest-priority region")
	}
	for _, probe := range probes[japanFast] {
		probe.tested = true
	}
	if !preferredStartupReady(rootMembers, "") {
		t.Fatal("startup should be ready when the highest-priority region has measured candidates")
	}
	assertRoute(regionPreferredGroupName+" - 日本", japanFast)
	markUnavailable := func(names ...string) {
		for _, name := range names {
			for _, probe := range probes[name] {
				probe.delay = math.MaxUint16
			}
		}
	}
	markUnavailable(japanSlow, japanFast)
	if !preferredStartupReady(rootMembers, "") {
		t.Fatal("failed probes in the first region should permit the next measured region")
	}
	assertRoute(regionPreferredGroupName+" - 美国", usFast)
	markUnavailable(usFast)
	for _, probe := range probes[germany] {
		probe.tested = false
	}
	if preferredStartupReady(rootMembers, "") {
		t.Fatal("startup should wait for unrestricted measurements after all preferred regions fail")
	}
	for _, probe := range probes[germany] {
		probe.tested = true
	}
	assertRoute(regionPreferredGroupName+" - 自动选择", germany)
}

func TestRegionPreferenceWithoutMatchingNodes(t *testing.T) {
	raw := config.DefaultRawConfig()
	raw.Proxy = []map[string]any{{"type": "direct", "name": "Test·德国|Fast"}}
	raw.Rule = []string{"MATCH,DIRECT"}

	applyRegionPreference(raw, []string{"日本", "美国"})
	parsed, err := Parse(raw)
	if err != nil {
		t.Fatal(err)
	}
	root := parsed.Proxies[regionPreferredGroupName].Adapter().(*outboundgroup.Fallback)
	if selected := root.Unwrap(nil, false); selected.Name() != regionPreferredGroupName+" - 自动选择" {
		t.Fatalf("unexpected fallback group: %s", selected.Name())
	}
}
