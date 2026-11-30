// Package connection 负责「连接前验证」：用与 Windows 客户端完全一致的
// YouTube 检测标准，确认候选节点真的能打开检测地址，再把最快且通过检测的
// 节点固定下来，并在返回成功前复核实际出站。
//
// 为什么不能只看延迟：
// mihomo 的 Proxy.URLTest 即使 HTTP 状态码不是 204 也会返回正延迟（只有
// dial / 请求本身失败才返回 error），状态码是否匹配只记录在该检测地址对应的
// extra 历史里。因此必须回读 extra[testURL]：alive == true、最后一条记录
// 的延迟与本次返回值一致、且记录时间不早于本次测试开始，才算真正通过。
//
// 本包刻意不依赖 cfa/native/config 或 cfa/native/app，这样可以在普通桌面
// 环境（非 Android）直接跑单元测试。
package connection

import (
	"context"
	"fmt"
	"strings"
	"sync"
	"time"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/common/utils"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
)

// 与 Windows 客户端（clash-verge-rev region_selection.rs）保持一致：
// 检测地址固定为 YouTube generate_204，单节点限时 3 秒，只接受 HTTP 204。
const (
	TestURL            = "https://www.youtube.com/generate_204?cvr_connection_check=1"
	TestTimeout        = 3 * time.Second
	TestTimeoutMillis  = 3000
	ExpectedStatusText = "204"
	OverallTimeout     = 60 * time.Second
	DefaultConcurrency = 16
	maxDepth           = 8

	// RegionGroupName 是 process.go 生成的地区优选组名前缀。
	RegionGroupName = "🌏 地区优选"
	// RegionSeparator 与 regionSeparator 一致，供外部构造成员名。
	RegionSeparator = " - "
	// AutoSelectLabel 是「全部节点里最快」的兜底组成员后缀。
	AutoSelectLabel = "自动选择"
)

var expectedStatus = func() utils.IntRanges[uint16] {
	ranges, err := utils.NewUnsignedRanges[uint16](ExpectedStatusText)
	if err != nil {
		panic(fmt.Sprintf("parse expected status: %s", err.Error()))
	}
	return ranges
}()

// Request 是一次连接验证的输入。生产环境由 tunnel 状态填充；测试可以直接构造。
type Request struct {
	// Mode 取 tunnel.Mode().String()：rule / global / direct。
	Mode string
	// Rules 使用 tunnel.Rules()，用于在规则模式下找到 MATCH 指向的默认组。
	Rules []C.Rule
	// Proxies 使用 tunnel.Proxies()。
	Proxies map[string]C.Proxy
	// Preferences 是用户勾选的地区名，保持勾选顺序（例如 ["日本", "美国"]）。
	Preferences []string
	// TestURL 留空时使用 TestURL；仅单元测试会覆盖。
	TestURL string
	// Timeout 留空时使用 TestTimeout。
	Timeout time.Duration
	// Concurrency 留空时使用 DefaultConcurrency。
	Concurrency int
}

// Result 会以 JSON 形式返回给 Kotlin；字段名与 Bridge/ConnectionVerification 对应。
type Result struct {
	OK      bool   `json:"ok"`
	Mode    string `json:"mode"`
	Group   string `json:"group"`
	Node    string `json:"node"`
	Delay   int    `json:"delay"`
	TestURL string `json:"testUrl"`
	Reason  string `json:"reason"`
	Checked int    `json:"checked"`
	Passed  int    `json:"passed"`
}

type candidate struct {
	node C.Proxy
	path []string
}

// Verify 按偏好地区顺序选节点，成功后复核实际出站。
func Verify(req Request) Result {
	testURL := req.TestURL
	if testURL == "" {
		testURL = TestURL
	}
	timeout := req.Timeout
	if timeout <= 0 {
		timeout = TestTimeout
	}
	concurrency := req.Concurrency
	if concurrency <= 0 {
		concurrency = DefaultConcurrency
	}

	result := Result{Mode: req.Mode, TestURL: testURL}

	// 直连模式保留原有行为：不做节点检测，也不改任何选择。
	if req.Mode == "direct" {
		result.OK = true
		result.Node = "DIRECT"
		return result
	}

	root := defaultGroup(req)
	if root == nil {
		result.Reason = "没有找到可用的默认代理组"
		return result
	}

	// MATCH 指向 DIRECT / REJECT / PASS 的配置（例如「分流全直连」或广告拦截
	// 默认拒绝）本来就不经过任何节点，没有可验证的出口。放行，保持原有行为。
	switch root.Type() {
	case C.Direct, C.Reject, C.RejectDrop, C.Pass, C.PassRule, C.Dns:
		result.OK = true
		result.Node = root.Name()
		return result
	}

	ctx, cancel := context.WithTimeout(context.Background(), OverallTimeout)
	defer cancel()

	var selected bool
	if regionRoot, ok := findRegionRoot(root, req.Preferences); ok {
		selected = verifyWithRegions(ctx, req, root, regionRoot, testURL, timeout, concurrency, &result)
	} else {
		selected = verifyFastest(ctx, root, testURL, timeout, concurrency, &result)
	}

	if !selected {
		return result
	}

	// 报成功之前必须确认流量真的会走这个节点。
	// 这一步同时防止 SelectionDao 里保存的旧选择或组自身的重算把已验证
	// 节点切走：只要实际链路不是刚验证的节点，就不允许发成功通知。
	actual, ok := confirmRoute(root, result.Node, testURL, uint16(result.Delay))
	if !ok {
		if actual == "" {
			result.Reason = "无法确认实际出站节点"
		} else {
			result.Reason = fmt.Sprintf("实际出站节点 %s 与已验证节点 %s 不一致", actual, result.Node)
		}
		result.OK = false
		return result
	}

	result.OK = true
	log.Infoln("[ConnectionCheck] verified route %s -> %s (%dms, %s)", result.Group, result.Node, result.Delay, result.TestURL)
	return result
}

// defaultGroup 找出当前模式下流量实际进入的组。
// - global: GLOBAL
// - rule: MATCH 规则的目标组（没有 MATCH 时退回 GLOBAL）
// - direct: 已在 Verify 中提前返回
func defaultGroup(req Request) C.Proxy {
	if req.Mode == "global" {
		return req.Proxies["GLOBAL"]
	}
	for _, rule := range req.Rules {
		if rule.RuleType() != C.MATCH {
			continue
		}
		if proxy := req.Proxies[rule.Adapter()]; proxy != nil {
			return proxy
		}
	}
	return req.Proxies["GLOBAL"]
}

func findRegionRoot(root C.Proxy, preferences []string) (C.Proxy, bool) {
	if root == nil || len(preferences) == 0 {
		return nil, false
	}
	if isRegionGroup(root) {
		return root, true
	}
	if group, ok := root.Adapter().(outboundgroup.ProxyGroup); ok {
		for _, member := range group.Proxies() {
			if isRegionGroup(member) {
				return member, true
			}
		}
	}
	return nil, false
}

func isRegionGroup(proxy C.Proxy) bool {
	return proxy != nil && strings.HasPrefix(proxy.Name(), RegionGroupName)
}

// verifyWithRegions 实现「1 日本、2 美国」的优先顺序：
// 依次处理每个地区，第一个有节点通过 YouTube 检测的地区就是结果；
// 所有偏好地区都失败时，才在「自动选择」组里取全部节点中最快的一个。
func verifyWithRegions(
	ctx context.Context,
	req Request,
	root C.Proxy,
	regionRoot C.Proxy,
	testURL string,
	timeout time.Duration,
	concurrency int,
	result *Result,
) bool {
	group, ok := regionRoot.Adapter().(outboundgroup.ProxyGroup)
	if !ok {
		result.Reason = "地区优选组类型异常"
		return false
	}

	// 清掉旧的固定选择：否则上一次保存的「自动选择」会绕过日本优先顺序。
	clearFixedSelection(root)
	clearFixedSelection(regionRoot)

	for _, region := range req.Preferences {
		member := findRegionMember(group, region)
		if member == nil {
			log.Infoln("[ConnectionCheck] region %s has no group", region)
			continue
		}
		nodes := collectCandidates(member)
		if len(nodes) == 0 {
			continue
		}

		best, delay, checked, passed := measureAll(ctx, nodes, testURL, timeout, concurrency)
		result.Checked += checked
		result.Passed += passed
		if best == nil {
			log.Infoln("[ConnectionCheck] region %s failed YouTube check (%d candidates)", region, checked)
			continue
		}
		if err := selectNode(member, best.node.Name()); err != nil {
			log.Warnln("[ConnectionCheck] select %s in %s: %s", best.node.Name(), member.Name(), err.Error())
			continue
		}
		result.Group = member.Name()
		result.Node = best.node.Name()
		result.Delay = int(delay)
		return true
	}

	auto := findAutoGroup(group)
	if auto == nil {
		result.Reason = "偏好地区都没有通过 YouTube 检测，且没有可用的自动选择组"
		return false
	}
	nodes := collectCandidates(auto)
	if len(nodes) == 0 {
		result.Reason = "自动选择组没有可测试的节点"
		return false
	}
	best, delay, checked, passed := measureAll(ctx, nodes, testURL, timeout, concurrency)
	result.Checked += checked
	result.Passed += passed
	if best == nil {
		result.Reason = fmt.Sprintf("%d 个候选节点均未在 %s 内返回 HTTP 204", result.Checked, timeout)
		return false
	}
	if err := selectNode(auto, best.node.Name()); err != nil {
		result.Reason = fmt.Sprintf("无法固定已验证节点：%s", err.Error())
		return false
	}
	result.Group = auto.Name()
	result.Node = best.node.Name()
	result.Delay = int(delay)
	return true
}

// verifyFastest 用于「没有配置地区偏好」：在默认组内取所有可测节点中
// 通过 YouTube 检测的最快节点。
func verifyFastest(
	ctx context.Context,
	root C.Proxy,
	testURL string,
	timeout time.Duration,
	concurrency int,
	result *Result,
) bool {
	nodes := collectCandidates(root)
	if len(nodes) == 0 {
		result.Reason = "默认组没有可测试的节点"
		return false
	}
	best, delay, checked, passed := measureAll(ctx, nodes, testURL, timeout, concurrency)
	result.Checked = checked
	result.Passed = passed
	if best == nil {
		result.Reason = fmt.Sprintf("%d 个候选节点均未在 %s 内返回 HTTP 204", checked, timeout)
		return false
	}
	if err := applyPath(root, best.path); err != nil {
		result.Reason = fmt.Sprintf("无法固定已验证节点：%s", err.Error())
		return false
	}
	result.Group = groupNameForPath(root, best.path)
	result.Node = best.node.Name()
	result.Delay = int(delay)
	return true
}

func findRegionMember(group outboundgroup.ProxyGroup, region string) C.Proxy {
	suffix := RegionSeparator + region
	for _, member := range group.Proxies() {
		if strings.HasSuffix(member.Name(), suffix) {
			return member
		}
	}
	return nil
}

func findAutoGroup(group outboundgroup.ProxyGroup) C.Proxy {
	suffix := RegionSeparator + AutoSelectLabel
	for _, member := range group.Proxies() {
		if strings.HasSuffix(member.Name(), suffix) {
			return member
		}
	}
	return nil
}

// collectCandidates 展开组，得到所有可测叶子节点以及到达它的组路径。
// 与 Windows 的 collect_candidates 一致：遇到 DIRECT/REJECT 之类的内建
// 目标不作为候选（它们不是订阅节点）。
func collectCandidates(root C.Proxy) []candidate {
	var result []candidate
	var walk func(node C.Proxy, path []string, depth int, seen map[string]bool)
	walk = func(node C.Proxy, path []string, depth int, seen map[string]bool) {
		if node == nil || depth > maxDepth {
			return
		}
		group, ok := node.Adapter().(outboundgroup.ProxyGroup)
		if !ok {
			if isTestableNode(node) {
				result = append(result, candidate{node: node, path: path})
			}
			return
		}
		for _, member := range group.Proxies() {
			name := member.Name()
			if name == "" || seen[name] {
				continue
			}
			seen[name] = true
			walk(member, append(path, name), depth+1, seen)
			delete(seen, name)
		}
	}
	walk(root, nil, 0, map[string]bool{})
	return result
}

func isTestableNode(proxy C.Proxy) bool {
	switch proxy.Type() {
	case C.Direct, C.Reject, C.RejectDrop, C.Compatible, C.Pass, C.PassRule, C.Dns:
		return false
	}
	return true
}

// measureAll 并发测试候选节点。返回最快且通过检测的节点、实测延迟、
// 实际测试数量与通过数量。
func measureAll(
	ctx context.Context,
	nodes []candidate,
	testURL string,
	timeout time.Duration,
	concurrency int,
) (*candidate, uint16, int, int) {
	type outcome struct {
		node  *candidate
		delay uint16
	}

	sem := make(chan struct{}, concurrency)
	var wg sync.WaitGroup
	var mu sync.Mutex
	var best *outcome
	checked, passed := 0, 0

	for index := range nodes {
		item := nodes[index]
		wg.Add(1)
		go func(item candidate) {
			defer wg.Done()
			select {
			case sem <- struct{}{}:
			case <-ctx.Done():
				return
			}
			defer func() { <-sem }()

			delay, ok := measure(ctx, item.node, testURL, timeout)

			mu.Lock()
			defer mu.Unlock()
			checked++
			if !ok {
				return
			}
			passed++
			if best == nil || delay < best.delay {
				candidateCopy := item
				best = &outcome{node: &candidateCopy, delay: delay}
			}
		}(item)
	}
	wg.Wait()

	if best == nil {
		return nil, 0, checked, passed
	}
	return best.node, best.delay, checked, passed
}

// measure 对单个节点执行一次 YouTube 检测。
//
// 只有同时满足以下条件才算通过：
//  1. URLTest 没有返回 error；
//  2. 该检测地址的 extra 记录 alive == true；
//  3. 最后一条历史延迟非 0 且与本次返回值一致；
//  4. 最后一条历史的时间不早于本次测试开始（排除旧测速结果）。
//
// 条件 2/3/4 就是「Mihomo 对 200/302 也可能返回正延迟」的兜底核对。
func measure(parent context.Context, proxy C.Proxy, testURL string, timeout time.Duration) (uint16, bool) {
	ctx, cancel := context.WithTimeout(parent, timeout)
	defer cancel()

	start := time.Now()
	delay, err := proxy.URLTest(ctx, testURL, expectedStatus)
	if err != nil {
		return 0, false
	}

	state, ok := proxy.ExtraDelayHistories()[testURL]
	if !ok || !state.Alive || len(state.History) == 0 {
		return 0, false
	}
	last := state.History[len(state.History)-1]
	if last.Time.Before(start) || last.Delay == 0 || last.Delay != delay {
		return 0, false
	}
	return delay, true
}

// applyPath 按候选路径逐级设置选择。path 为空表示根本身就是叶子节点。
func applyPath(root C.Proxy, path []string) error {
	current := root
	for _, name := range path {
		group, ok := current.Adapter().(outboundgroup.ProxyGroup)
		if !ok {
			return fmt.Errorf("%s 不是组", current.Name())
		}
		var member C.Proxy
		for _, candidateMember := range group.Proxies() {
			if candidateMember.Name() == name {
				member = candidateMember
				break
			}
		}
		if member == nil {
			return fmt.Errorf("%s 中不存在 %s", current.Name(), name)
		}
		if err := selectNode(current, name); err != nil {
			return err
		}
		current = member
	}
	return nil
}

// selectNode 固定组的选择。URLTest / Fallback 用 ForceSet，避免再触发一次
// 额外探测或让周期性健康检查立刻改回别的节点；Selector 用 Set。
func selectNode(group C.Proxy, name string) error {
	proxyGroup, ok := group.Adapter().(outboundgroup.ProxyGroup)
	if !ok {
		return fmt.Errorf("%s 不是组", group.Name())
	}
	found := false
	for _, member := range proxyGroup.Proxies() {
		if member.Name() == name {
			found = true
			break
		}
	}
	if !found {
		return fmt.Errorf("%s 中不存在 %s", group.Name(), name)
	}
	if setter, ok := group.Adapter().(interface{ ForceSet(string) }); ok {
		setter.ForceSet(name)
		return nil
	}
	if setter, ok := group.Adapter().(interface{ Set(string) error }); ok {
		return setter.Set(name)
	}
	return fmt.Errorf("%s 不支持选择节点", group.Name())
}

// clearFixedSelection 清除 Fallback / URLTest 上的固定选择，保证地区顺序
// 或「组内最快」的判定不被上一次保存的选择绕过。
func clearFixedSelection(proxy C.Proxy) {
	if proxy == nil {
		return
	}
	if setter, ok := proxy.Adapter().(interface{ ForceSet(string) }); ok {
		setter.ForceSet("")
	}
}

// confirmRoute 沿组链取实际叶子节点，并核对它确实是通过本次检测的节点。
func confirmRoute(root C.Proxy, expectedNode string, testURL string, delay uint16) (string, bool) {
	leaf, ok := activeLeaf(root)
	if !ok || leaf == nil {
		return "", false
	}
	if leaf.Name() != expectedNode {
		return leaf.Name(), false
	}
	if !leaf.AliveForTestUrl(testURL) || leaf.LastDelayForTestUrl(testURL) != delay {
		return leaf.Name(), false
	}
	return leaf.Name(), true
}

func activeLeaf(root C.Proxy) (C.Proxy, bool) {
	current := root
	for depth := 0; depth < maxDepth; depth++ {
		group, ok := current.Adapter().(outboundgroup.ProxyGroup)
		if !ok {
			return current, true
		}
		now := group.Now()
		if now == "" {
			return nil, false
		}
		var member C.Proxy
		for _, candidateMember := range group.Proxies() {
			if candidateMember.Name() == now {
				member = candidateMember
				break
			}
		}
		if member == nil {
			return nil, false
		}
		current = member
	}
	return nil, false
}

func groupNameForPath(root C.Proxy, path []string) string {
	if len(path) >= 2 {
		return path[len(path)-2]
	}
	if len(path) == 1 {
		return root.Name()
	}
	return root.Name()
}
