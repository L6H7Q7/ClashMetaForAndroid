package config

import (
	"math"

	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	P "github.com/metacubex/mihomo/constant/provider"
)

type regionAvailability struct {
	C.Proxy
	group *outboundgroup.URLTest
}

func (p regionAvailability) AliveForTestUrl(url string) bool {
	// The unrestricted speed-test group is the final choice.
	if p.group == nil {
		return true
	}
	for _, node := range p.group.Proxies() {
		if node.Type() != C.Compatible && node.LastDelayForTestUrl(url) < math.MaxUint16 {
			return true
		}
	}
	return false
}

type regionPriorityProvider struct {
	P.ProxyProvider
	members []C.Proxy
}

func (p regionPriorityProvider) Proxies() []C.Proxy {
	return p.members
}

type globalRegionGroup struct {
	*outboundgroup.Fallback
	originalProviders []P.ProxyProvider
}

func (g globalRegionGroup) Providers() []P.ProxyProvider {
	// The proxy screen uses these providers to list the profile's groups.
	return g.originalProviders
}

func configureGlobalRegionFallback(cfg *config.Config, preferred C.Proxy, provider P.ProxyProvider, url string) {
	global, ok := cfg.Proxies["GLOBAL"].(*adapter.Proxy)
	if !ok {
		return
	}
	original, ok := global.Adapter().(outboundgroup.ProxyGroup)
	if !ok {
		return
	}
	selected := regionPriorityProvider{
		ProxyProvider: provider,
		members:       []C.Proxy{regionAvailability{Proxy: preferred}},
	}
	fallback, err := outboundgroup.NewFallback(outboundgroup.GroupCommonOption{
		Name: "GLOBAL",
		URL:  url,
	}, outboundgroup.FallbackOption{}, cfg.Proxies["COMPATIBLE"], []P.ProxyProvider{selected})
	if err == nil {
		global.ProxyAdapter = globalRegionGroup{Fallback: fallback, originalProviders: original.Providers()}
	}
}

func configureRegionFallback(cfg *config.Config, groups []map[string]any) {
	for _, raw := range groups {
		if raw[regionPriorityGroupKey] != true {
			continue
		}
		name, _ := raw["name"].(string)
		root, ok := cfg.Proxies[name].(*adapter.Proxy)
		if !ok {
			continue
		}
		group, ok := root.Adapter().(*outboundgroup.Selector)
		if !ok {
			continue
		}
		providers := group.Providers()
		if len(providers) != 1 {
			continue
		}

		provider := providers[0]
		original := provider.Proxies()
		if len(original) == 0 {
			continue
		}
		members := make([]C.Proxy, 0, len(original))
		for _, proxy := range original[:len(original)-1] {
			child, ok := proxy.Adapter().(*outboundgroup.URLTest)
			if ok {
				members = append(members, regionAvailability{Proxy: proxy, group: child})
			}
		}
		if len(members) != len(original)-1 {
			continue
		}
		members = append(members, regionAvailability{Proxy: original[len(original)-1]})
		wrapped := regionPriorityProvider{ProxyProvider: provider, members: members}

		// Only the regional URL-test groups run automatic checks. Use their
		// results directly, so an early probe through a group's first node
		// cannot mark the entire region unavailable.
		url, _ := raw["url"].(string)
		fallback, err := outboundgroup.NewFallback(outboundgroup.GroupCommonOption{
			Name: name,
			URL:  url,
		}, outboundgroup.FallbackOption{}, group.EmptyFallback(), []P.ProxyProvider{wrapped})
		if err == nil {
			root.ProxyAdapter = fallback
			configureGlobalRegionFallback(cfg, root, provider, url)
			return
		}
	}
}
