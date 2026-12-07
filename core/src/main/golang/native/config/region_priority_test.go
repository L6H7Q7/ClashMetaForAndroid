package config

import (
	"reflect"
	"testing"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/config"
)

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
	root := parsed.Proxies[regionPreferredGroupName].Adapter().(outboundgroup.ProxyGroup)
	global := parsed.Proxies["GLOBAL"].Adapter().(globalRegionGroup)
	if global.Now() != regionPreferredGroupName {
		t.Fatalf("global route = %q, want %q", global.Now(), regionPreferredGroupName)
	}
	rootMembers := root.Proxies()
	if len(rootMembers) != 1 {
		t.Fatalf("wanted only Japan, got %d entries", len(rootMembers))
	}
	region := rootMembers[0].Adapter().(outboundgroup.ProxyGroup)
	var names []string
	for _, node := range region.Proxies() {
		names = append(names, node.Name())
	}
	if !reflect.DeepEqual(names, []string{"REJECT", japanSlow, japanFast}) {
		t.Fatalf("preferred group contains %v", names)
	}
	if region.Now() != "REJECT" {
		t.Fatalf("preferred group must stay closed before verification, got %q", region.Now())
	}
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
	preferred := parsed.Proxies[regionPreferredGroupName].Adapter().(outboundgroup.ProxyGroup)
	region := preferred.Proxies()[0].Adapter().(outboundgroup.ProxyGroup)
	if len(region.Proxies()) != 1 || region.Now() != "REJECT" {
		t.Fatalf("an empty region must stay closed, got %q", region.Now())
	}
}
