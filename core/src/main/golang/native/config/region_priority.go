package config

import (
	"github.com/metacubex/mihomo/adapter"
	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	P "github.com/metacubex/mihomo/constant/provider"
)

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

func configureGlobalRegionSelection(cfg *config.Config, preferred C.Proxy, provider P.ProxyProvider) {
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
		members:       []C.Proxy{preferred},
	}
	fallback, err := outboundgroup.NewFallback(outboundgroup.GroupCommonOption{Name: "GLOBAL"}, outboundgroup.FallbackOption{}, cfg.Proxies["COMPATIBLE"], []P.ProxyProvider{selected})
	if err == nil {
		global.ProxyAdapter = globalRegionGroup{Fallback: fallback, originalProviders: original.Providers()}
	}
}

func configureRegionSelection(cfg *config.Config, groups []map[string]any) {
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

		configureGlobalRegionSelection(cfg, root, providers[0])
		return
	}
}
