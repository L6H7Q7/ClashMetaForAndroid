package config

import (
	"encoding/json"
	"errors"
	"fmt"
	"regexp"
	"sort"
	"strings"

	"github.com/dlclark/regexp2"

	"cfa/native/common"
	"cfa/native/connection"

	"github.com/metacubex/mihomo/common/utils"
	"github.com/metacubex/mihomo/config"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
	rulecommon "github.com/metacubex/mihomo/rules/common"
)

var processors = []processor{
	patchExternalController, // must before patchOverride, so we only apply ExternalController in Override settings
	patchOverride,
	patchGeneral,
	patchProfile,
	patchDns,
	patchTun,
	patchListeners,
	patchProviders,
	patchRegionFilter, // must before validConfig: keep validation seeing the final proxy-groups
	patchDirectDomains,
	validConfig,
}

type processor func(cfg *config.RawConfig, profileDir string) error

func patchOverride(cfg *config.RawConfig, _ string) error {
	if err := json.NewDecoder(strings.NewReader(ReadOverride(OverrideSlotPersist))).Decode(cfg); err != nil {
		log.Warnln("Apply persist override: %s", err.Error())
	}
	if err := json.NewDecoder(strings.NewReader(ReadOverride(OverrideSlotSession))).Decode(cfg); err != nil {
		log.Warnln("Apply session override: %s", err.Error())
	}

	return nil
}

func patchExternalController(cfg *config.RawConfig, _ string) error {
	cfg.ExternalController = ""
	cfg.ExternalControllerTLS = ""

	return nil
}

func patchGeneral(cfg *config.RawConfig, profileDir string) error {
	cfg.Interface = ""
	cfg.RoutingMark = 0
	if cfg.ExternalController != "" || cfg.ExternalControllerTLS != "" {
		cfg.ExternalUI = profileDir + "/ui"
	}

	return nil
}

func patchProfile(cfg *config.RawConfig, _ string) error {
	cfg.Profile.StoreSelected = false
	cfg.Profile.StoreFakeIP = true

	return nil
}

func patchDns(cfg *config.RawConfig, _ string) error {
	if !cfg.DNS.Enable {
		cfg.DNS = config.DefaultRawConfig().DNS
		cfg.DNS.Enable = true
		cfg.DNS.NameServer = defaultNameServers
		cfg.DNS.EnhancedMode = C.DNSFakeIP
		cfg.DNS.FakeIPRange = defaultFakeIPRange
		cfg.DNS.FakeIPFilter = defaultFakeIPFilter

		cfg.ClashForAndroid.AppendSystemDNS = true
	}

	if cfg.ClashForAndroid.AppendSystemDNS {
		cfg.DNS.NameServer = append(cfg.DNS.NameServer, "system://")
	}

	return nil
}

func patchTun(cfg *config.RawConfig, _ string) error {
	cfg.Tun.Enable = false
	cfg.Tun.AutoRoute = false
	cfg.Tun.AutoDetectInterface = false
	return nil
}

func patchListeners(cfg *config.RawConfig, _ string) error {
	newListeners := make([]map[string]any, 0, len(cfg.Listeners))
	for _, mapping := range cfg.Listeners {
		if proxyType, existType := mapping["type"].(string); existType {
			switch proxyType {
			case "tproxy", "redir", "tun":
				continue // remove those listeners which is not supported
			}
		}
		newListeners = append(newListeners, mapping)
	}
	cfg.Listeners = newListeners
	return nil
}

func patchProviders(cfg *config.RawConfig, profileDir string) error {
	forEachProviders(cfg, func(index int, total int, key string, provider map[string]any, prefix string) {
		path, _ := provider["path"].(string)
		if len(path) > 0 {
			path = common.ResolveAsRoot(path)
		} else if url, ok := provider["url"].(string); ok {
			path = prefix + "/" + utils.MakeHash([]byte(url)).String() // same as C.GetPathByHash
		} else {
			return // both path and url are empty, maybe inline provider
		}
		provider["path"] = profileDir + "/providers/" + path
	})

	return nil
}

// ---------------------------------------------------------------------------
// 假节点剔除 + 地区优选组
// ---------------------------------------------------------------------------
//
// 背景：部分机场把「剩余流量：905.66 GB」「套餐到期：2026-12-14」这类运营文案
// 当成节点塞进 proxies 列表，甚至塞进 url-test 组。url-test 会给它们测出极低
// 延迟并选中，而选中这些"节点"实际等同于断网。
//
// 设计原则（按重要程度）：
//   1. 最坏情况必须是「没剔掉」（等于现状），绝不能是「删错」（等于断网）。
//      因此判假用两段式黑名单 + 域名形态识别，不做「必须含中文地区词才算真」
//      的白名单反推 —— 换一份纯英文命名的订阅时，白名单会把真节点全删光。
//   2. 只动 url-test / fallback / load-balance 这三类自动测速组的 proxies 列表。
//      select / relay 组里的条目是用户手动选择的语义，剔除会破坏用户预期。
//   3. 组名引用一律保留：组里常有「自动选择」「故障转移」这类指向其他组的条目，
//      它们不含地区词也不像域名，若不特殊保护会被误判成假节点删掉，导致组失效。
//   4. 过滤后为空的组原样保留不剔：空组会让内核在加载时报错或让该组不可用，
//      宁可保留一个含假节点的组（现状行为），也不要制造一个坏配置。
//   5. 绝不修改 cfg.Proxy：节点定义本身是用户订阅内容，剔除只发生在引用处。
//
// 用户设置约定：Kotlin 侧把地区列表写进 session override 的 JSON，字段名
// `region-filter`，值为逗号（中英文逗号均可）或空白分隔的地区名，例如：
//   {"region-filter": "香港,日本,美国"}
//
// 本 processor 内含两个动作，依赖关系不同，必须分开执行：
//   a) 「剔除自动测速组里的假节点」—— 无条件执行，与用户是否设置地区无关。
//      假节点被 url-test 选中等同于断网，这是纯粹的缺陷修复，不应以「用户
//      配了地区」为前提；否则不配地区的用户仍然会被自动选择带到假节点上。
//   b) 「造地区优选组」—— 才依赖 region-filter；读不到或解析为空时跳过造组。
// 因此「读不到该字段」的语义是：仍然剔除，只是不新增组。剔除后的组数量与
// 成员只会变少（指向其他组的引用与空组受保护），不会产生新的失效风险。
// ---------------------------------------------------------------------------

// regionFilterKey 是 session override JSON 中承载地区勾选的字段名。
const regionFilterKey = "region-filter"

// regionPreferredGroupName 是动态生成的地区优选组名称。放在名字里带 emoji
// 是为了在组列表里一眼可辨，且不会与常见机场的组名撞名。
//
// 与 connection 包共用同一个常量：连接验证要靠这个前缀找到地区组，
// 两边各写一份字符串迟早会漂移。
const regionPreferredGroupName = connection.RegionGroupName
const regionPriorityGroupKey = "x-cmfa-region-priority"

// proxyGroupTypeAuto 列出「会自动测速选节点」的组类型，只有这些组的 proxies
// 列表需要剔除假节点。其余类型（select/relay 等）保持原样。
var proxyGroupTypeAuto = map[string]bool{
	"url-test":     true,
	"fallback":     true,
	"load-balance": true,
}

// fakeProxyKeywords 是机场广告位节点的文案特征。命中即判假。
var fakeProxyKeywords = []string{
	"剩余流量",
	"套餐到期",
	"建议每日更新",
	"有异常请重启",
	"距离下次重置",
}

// domainLikeNamePattern 匹配「看起来像裸域名」的条目，例如 s0.awsstatic.com。
// 这类条目也是广告位，不是节点。带端口的情况一并覆盖。
var domainLikeNamePattern = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9.\-]*\.(com|net|org|io|cn|xyz|top|cc|me)(:\d+)?$`)

// regionTagPattern 从合法节点名里抽取地区段。约定形态为
// `🇺🇸KL·美国|凤凰城1`，其中「·」与「|」之间的即地区名。
var regionTagPattern = regexp.MustCompile(`·(.+?)\|`)

// knownRegions 是界面上可勾选的地区白名单。它**只用于**给候选节点分类，
// 不用来判定真假 —— 见文件头设计原则第 1 条。
var knownRegions = map[string]bool{
	"香港":  true,
	"台湾":  true,
	"日本":  true,
	"新加坡": true,
	"美国":  true,
	"韩国":  true,
	"英国":  true,
	"德国":  true,
	"法国":  true,
	"荷兰":  true,
	"泰国":  true,
}

// readRegionFilter 从 session override 的 JSON 中取出地区勾选。
// ReadOverride 返回的是整段 JSON（默认 "{}"），因此这里解析自定义字段，
// 而不是按 key 查表。解析失败一律当作「未设置」，不介入配置。
func readRegionFilter() string {
	var probe struct {
		RegionFilter string `json:"region-filter"`
	}
	if err := json.Unmarshal([]byte(ReadOverride(OverrideSlotSession)), &probe); err != nil {
		return ""
	}
	return strings.TrimSpace(probe.RegionFilter)
}

// ReadRegionFilterList 返回用户勾选的地区（保持勾选顺序）。
// 连接验证用它决定「先日本、再美国」的尝试顺序。
func ReadRegionFilterList() []string {
	return parseRegionFilter(readRegionFilter())
}

// parseRegionFilter 保留用户勾选顺序，忽略未知和重复地区。
func parseRegionFilter(raw string) []string {
	var regions []string
	seen := make(map[string]bool)
	fields := strings.FieldsFunc(raw, func(r rune) bool {
		switch r {
		case ',', '，', '、', ';', '；', ' ', '\t', '\n', '\r':
			return true
		}
		return false
	})
	for _, name := range fields {
		if knownRegions[name] && !seen[name] {
			regions = append(regions, name)
			seen[name] = true
		}
	}
	return regions
}

// isFakeProxyName 两段式判定：广告文案关键字 → 裸域名形态。
//
// 判假前先排除合法节点名的干扰：形如 `🇺🇸KL·美国|凤凰城1` 的名字同时含「·」
// 和「|」，属明确的节点名形态，直接按真节点处理，不去匹配域名规则，避免把
// 某些恰好含点号的节点名误杀。
//
// 空串不判假：空名通常是配置书写问题，删除它可能连带删掉用户唯一可用的条目，
// 交给内核自己做校验更安全。
func isFakeProxyName(name string) bool {
	if name == "" {
		return false
	}

	if strings.Contains(name, "·") && strings.Contains(name, "|") {
		return false
	}

	for _, keyword := range fakeProxyKeywords {
		if strings.Contains(name, keyword) {
			return true
		}
	}

	return domainLikeNamePattern.MatchString(name)
}

// extractRegion 返回节点名里的地区名（必须属于 knownRegions）。
func extractRegion(name string) (string, bool) {
	match := regionTagPattern.FindStringSubmatch(name)
	if len(match) < 2 {
		return "", false
	}
	region := strings.TrimSpace(match[1])
	if !knownRegions[region] {
		return "", false
	}
	return region, true
}

// groupNameSet 收集所有组的名字，用于判断某个条目是否是「指向其他组的引用」。
func groupNameSet(groups []map[string]any) map[string]bool {
	names := make(map[string]bool, len(groups))
	for _, group := range groups {
		if name, ok := group["name"].(string); ok && name != "" {
			names[name] = true
		}
	}
	return names
}

// proxyNamesOf 把组里 proxies 字段统一转成 []any。
// YAML 解析出来通常是 []any，这里额外兼容 []string，取不到返回 nil。
func proxyNamesOf(group map[string]any) []any {
	switch value := group["proxies"].(type) {
	case []any:
		return value
	case []string:
		converted := make([]any, len(value))
		for index, name := range value {
			converted[index] = name
		}
		return converted
	default:
		return nil
	}
}

// nonProxyTargets never reach a proxy node, so rules pointing at them keep
// their meaning after the preference is applied.
var nonProxyTargets = map[string]bool{
	"DIRECT":      true,
	"REJECT":      true,
	"REJECT-DROP": true,
	"PASS":        true,
	"PASS-RULE":   true,
	"COMPATIBLE":  true,
	"DNS":         true,
}

// retargetRule sends a proxy-targeting rule to the preferred route while keeping
// its kind, payload and trailing params (for example no-resolve). Rules without
// a proxy target stay untouched.
func retargetRule(rule, preferred string) (string, bool) {
	ruleType, payload, target, params := rulecommon.ParseRulePayload(rule, true)
	if target == "" || target == preferred || nonProxyTargets[strings.ToUpper(target)] {
		return rule, false
	}
	if ruleType == "MATCH" {
		return "MATCH," + preferred, true
	}
	fields := make([]string, 0, len(params)+3)
	fields = append(fields, ruleType, payload, preferred)
	fields = append(fields, params...)
	return strings.Join(fields, ","), true
}

func applyRegionPreference(cfg *config.RawConfig, regions []string) {
	if len(regions) == 0 {
		return
	}

	region := regions[0]
	var nodes []string

	usedNames := groupNameSet(cfg.ProxyGroup)
	providers := make([]string, 0, len(cfg.ProxyProvider))
	for name := range cfg.ProxyProvider {
		usedNames[name] = true
		providers = append(providers, name)
	}
	sort.Strings(providers)
	for _, proxy := range cfg.Proxy {
		name, ok := proxy["name"].(string)
		if !ok || name == "" {
			continue
		}
		usedNames[name] = true
		if isFakeProxyName(name) {
			continue
		}
		if detected, ok := extractRegion(name); ok && detected == region {
			nodes = append(nodes, name)
		}
	}

	defaultIndex := len(cfg.Rule)
	replaceDefault := true
	for index, rule := range cfg.Rule {
		ruleType, _, target, _ := rulecommon.ParseRulePayload(rule, true)
		if ruleType != "MATCH" {
			continue
		}
		// Preserve explicit blocking and pass-through defaults in rule mode.
		replaceDefault = target != "" && target != "REJECT" && target != "REJECT-DROP" &&
			target != "PASS" && target != "PASS-RULE"
		defaultIndex = index
		break
	}

	reserveName := func(base string) string {
		name := base
		for suffix := 2; usedNames[name]; suffix++ {
			name = fmt.Sprintf("%s (%d)", base, suffix)
		}
		usedNames[name] = true
		return name
	}
	preferred := reserveName(regionPreferredGroupName)
	member := reserveName(preferred + connection.RegionSeparator + region)
	// Start closed. Only a successful ChatGPT probe may select a node.
	regional := map[string]any{
		"name":    member,
		"type":    "select",
		"hidden":  true,
		"proxies": append([]string{"REJECT"}, nodes...),
	}
	if len(providers) > 0 {
		regional["use"] = providers
		regional["filter"] = `·\s*` + regexp.QuoteMeta(region) + `\s*\|`
		regional["exclude-filter"] = strings.Join(fakeProxyKeywords, "|") + "|" + domainLikeNamePattern.String()
	}
	group := map[string]any{
		"name":                 preferred,
		"type":                 "select",
		"hidden":               true,
		"proxies":              []string{member},
		regionPriorityGroupKey: true,
	}
	added := []map[string]any{group, regional}
	if replaceDefault {
		cfg.ProxyGroup = append(added, cfg.ProxyGroup...)
		match := "MATCH," + preferred
		if defaultIndex == len(cfg.Rule) {
			cfg.Rule = append(cfg.Rule, match)
		} else {
			cfg.Rule[defaultIndex] = match
		}
	} else {
		cfg.ProxyGroup = append(cfg.ProxyGroup, added...)
	}

	// Every rule that sends traffic to a proxy must go through the preferred
	// route; otherwise groups such as an airport's auto-select group can pick a
	// node outside the chosen region after the core re-evaluates them.
	for index, rule := range cfg.Rule {
		if next, changed := retargetRule(rule, preferred); changed {
			cfg.Rule[index] = next
		}
	}
}

// patchRegionFilter 剔除自动测速组里的假节点，并按地区勾选造一个优选组。
// 它必须注册在 validConfig 之前：这样配置校验（以及后续 ParseRawConfig、
// hub.ApplyConfig）看到的就是修正后的最终 proxy-groups，不会出现「校验时
// 一个样、运行时另一个样」的错位。
//
// 执行顺序有明确要求：
//  1. 先无条件剔除（不读任何设置）—— 见下方第一个循环。
//  2. 再读 region-filter 决定是否造组 —— 见函数末尾。
//
// 两段顺序不能调换，也不能让 region-filter 为空时提前 return，否则「剔除」
// 会被「用户没配地区」一起短路掉，等于该修没修。
func patchRegionFilter(cfg *config.RawConfig, _ string) error {
	// 这里只解析设置，不据此提前返回：剔除段必须无条件走到。
	regions := parseRegionFilter(readRegionFilter())
	groupNames := groupNameSet(cfg.ProxyGroup)

	for _, group := range cfg.ProxyGroup {
		delete(group, regionPriorityGroupKey)
		groupType, _ := group["type"].(string)
		if !proxyGroupTypeAuto[groupType] {
			continue // select / relay / 取不到类型：一律不动
		}

		proxies := proxyNamesOf(group)
		if len(proxies) == 0 {
			continue
		}

		filtered := make([]any, 0, len(proxies))
		for _, item := range proxies {
			name, ok := item.(string)
			if !ok {
				filtered = append(filtered, item) // 非字符串原样保留
				continue
			}
			// 指向其他组的引用必须保留：删了会让组失去可选项。
			if groupNames[name] {
				filtered = append(filtered, item)
				continue
			}
			if isFakeProxyName(name) {
				continue
			}
			filtered = append(filtered, item)
		}

		// 全被剔光说明判定过于激进（或该组本来就是全假节点），保留原样。
		if len(filtered) == 0 {
			continue
		}

		group["proxies"] = filtered
	}

	applyRegionPreference(cfg, regions)

	return nil
}

func patchDirectDomains(cfg *config.RawConfig, _ string) error {
	var session struct {
		DirectDomains []string `json:"direct-domains"`
	}
	if err := json.Unmarshal([]byte(ReadOverride(OverrideSlotSession)), &session); err != nil {
		return err
	}
	cfg.Rule = prependDirectDomains(cfg.Rule, session.DirectDomains)
	return nil
}

func validConfig(cfg *config.RawConfig, _ string) error {
	if len(cfg.Proxy) == 0 && len(cfg.ProxyProvider) == 0 {
		return errors.New("profile does not contain `proxies` or `proxy-providers`")
	}

	if _, err := regexp2.Compile(cfg.ClashForAndroid.UiSubtitlePattern, 0); err != nil {
		return fmt.Errorf("compile ui-subtitle-pattern: %s", err.Error())
	}

	return nil
}

func process(cfg *config.RawConfig, profileDir string) error {
	for _, p := range processors {
		if err := p(cfg, profileDir); err != nil {
			return err
		}
	}

	return nil
}
