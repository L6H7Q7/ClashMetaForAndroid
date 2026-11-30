package config

import (
	"os"
	P "path"
	"runtime"
	"strings"

	"cfa/native/app"

	"github.com/metacubex/mihomo/adapter/provider"
	"github.com/metacubex/mihomo/common/convert"
	"github.com/metacubex/mihomo/common/yaml"
	"github.com/metacubex/mihomo/config"
	"github.com/metacubex/mihomo/hub"
	"github.com/metacubex/mihomo/log"
)

func UseCachedProxyProviders(cfg *config.RawConfig) {
	for _, mapping := range cfg.ProxyProvider {
		delete(mapping, "health-check")
		kind, _ := mapping["type"].(string)
		if kind != "http" && kind != "file" {
			continue
		}
		path, _ := mapping["path"].(string)
		if data, err := os.ReadFile(path); err == nil {
			var cached provider.ProxySchema
			if yaml.Unmarshal(data, &cached) == nil && len(cached.Proxies) > 0 {
				mapping["payload"] = cached.Proxies
			} else if proxies, err := convert.ConvertsV2Ray(data); err == nil && len(proxies) > 0 {
				mapping["payload"] = proxies
			}
		}
		// Leave the provider dormant. The parser exposes its inline fallback
		// without fetching the remote source or starting scheduled updates.
	}
}

func logDns(cfg *config.RawConfig) {
	bytes, err := yaml.Marshal(&cfg.DNS)
	if err != nil {
		log.Warnln("Marshal dns: %s", err.Error())

		return
	}

	log.Infoln("dns:")

	for _, line := range strings.Split(string(bytes), "\n") {
		log.Infoln("  %s", line)
	}
}

func UnmarshalAndPatch(profilePath string) (*config.RawConfig, error) {
	configPath := P.Join(profilePath, "config.yaml")

	configData, err := os.ReadFile(configPath)
	if err != nil {
		return nil, err
	}

	rawConfig, err := config.UnmarshalRawConfig(configData)
	if err != nil {
		return nil, err
	}

	if err := process(rawConfig, profilePath); err != nil {
		return nil, err
	}

	return rawConfig, nil
}

func Parse(rawConfig *config.RawConfig) (*config.Config, error) {
	cfg, err := config.ParseRawConfig(rawConfig)
	if err != nil {
		return nil, err
	}

	configureRegionFallback(cfg, rawConfig.ProxyGroup)
	return cfg, nil
}

func Load(path string, waitForRegion bool) error {
	rawCfg, err := UnmarshalAndPatch(path)
	if err != nil {
		log.Errorln("Load %s: %s", path, err.Error())

		return err
	}

	logDns(rawCfg)

	cfg, err := Parse(rawCfg)
	if err != nil {
		log.Errorln("Load %s: %s", path, err.Error())

		return err
	}

	// like hub.Parse()
	hub.ApplyConfig(cfg)

	app.ApplySubtitlePattern(rawCfg.ClashForAndroid.UiSubtitlePattern)

	// 旧的「等待首选地区健康检查」轮询已经移除：
	// 连接验证改为 Clash.verifyConnection()，在 ConfigurationModule 恢复完
	// 保存的选择之后主动测 YouTube，并按偏好顺序固定通过检测的最快节点。
	// 保留 waitForRegion 参数只为兼容现有调用方（load.go 是 native 边界）。
	_ = waitForRegion

	runtime.GC()

	return nil
}

func LoadDefault() {
	cfg, err := config.Parse([]byte{})
	if err != nil {
		panic(err.Error())
	}

	hub.ApplyConfig(cfg)
}
