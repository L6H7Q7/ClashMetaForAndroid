package tunnel

import (
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/tunnel"
)

func QueryMode() string {
	return tunnel.Mode().String()
}

// Rules 暴露当前生效的规则链，供连接验证找到 MATCH 指向的默认组。
func Rules() []C.Rule {
	return tunnel.Rules()
}

// Proxies 暴露当前代理表，供连接验证展开组与节点。
func Proxies() map[string]C.Proxy {
	return tunnel.Proxies()
}
