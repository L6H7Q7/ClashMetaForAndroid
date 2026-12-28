package connection

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/common/utils"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/listener/inner"
	"github.com/metacubex/mihomo/log"
)

// Keep the probe in sync with Clash Verge Rev.
const (
	TestURL            = "https://api.openai.com/compliance/cookie_requirements"
	TestTimeout        = 3 * time.Second
	TestTimeoutMillis  = 3000
	ExpectedStatusText = "200"
	OverallTimeout     = 60 * time.Second
	DefaultConcurrency = 16
	maxDepth           = 8

	// RegionGroupName 是 process.go 生成的地区优选组名前缀。
	RegionGroupName = "🌏 地区优选"
	// RegionSeparator 与 regionSeparator 一致，供外部构造成员名。
	RegionSeparator = " - "
)

const recheckTimeout = 15 * time.Second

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
	Preferences  []string
	ManualGroup  string
	ManualNode   string
	PreviousNode string
	// TestURL 留空时使用 TestURL；仅单元测试会覆盖。
	TestURL string
	// Timeout 留空时使用 TestTimeout。
	Timeout time.Duration
	// Concurrency 留空时使用 DefaultConcurrency。
	Concurrency int
}

// Result 会以 JSON 形式返回给 Kotlin；字段名与 Bridge/ConnectionVerification 对应。
type RankedNode struct {
	Name  string `json:"name"`
	Delay uint16 `json:"delay"`
}

type Result struct {
	Ranked  []RankedNode `json:"ranked,omitempty"`
	OK      bool         `json:"ok"`
	Mode    string       `json:"mode"`
	Group   string       `json:"group"`
	Node    string       `json:"node"`
	Delay   int          `json:"delay"`
	TestURL string       `json:"testUrl"`
	Reason  string       `json:"reason"`
	Checked int          `json:"checked"`
	Passed  int          `json:"passed"`
}

type candidate struct {
	node C.Proxy
	path []string
}

// Verify selects a candidate and confirms the applied route.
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
	if req.ManualNode != "" && req.ManualGroup == "" && (req.Mode == "direct" || len(req.Preferences) > 0) {
		result.Reason = "代理模式或地区偏好已变化，请重新选择"
		return result
	}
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
	if len(req.Preferences) > 0 {
		regionRoot, ok := findRegionRoot(root, req.Preferences)
		if !ok {
			result.Reason = "偏好地区没有可测速的节点"
			return result
		}
		selected = verifyRegion(ctx, root, regionRoot, req.Preferences[0], req.PreviousNode, testURL, timeout, concurrency, &result)
	} else {
		nodes := collectCandidates(root)
		if req.ManualNode != "" {
			var manual []candidate
			// Startup picks a leaf, even when it is nested under several groups.
			// Existing group-based selections still target a member of that group.
			for _, item := range nodes {
				if req.ManualGroup == "" {
					if item.node.Name() == req.ManualNode {
						manual = append(manual, item)
					}
					continue
				}
				group := root.Name()
				for _, member := range item.path {
					if group == req.ManualGroup && member == req.ManualNode {
						manual = append(manual, item)
						break
					}
					group = member
				}
			}
			if len(manual) == 0 {
				result.Reason = "所选节点已不在当前配置中"
				return result
			}
			nodes = manual
		}
		selected = verifyFastest(ctx, root, nodes, testURL, timeout, concurrency, &result)
		result.Ranked = nil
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

func verifyRegion(ctx context.Context, root, regionRoot C.Proxy, region, previous, testURL string,
	timeout time.Duration, concurrency int, result *Result) bool {
	nodes, err := regionCandidates(root, regionRoot, region)
	if err != nil {
		result.Reason = err.Error()
		return false
	}
	// A profile refresh rebuilds the selectors. Preserve the previous node
	// if it is still present in the same preferred region.
	for _, item := range nodes {
		if item.node.Name() == previous && applyPath(root, item.path) == nil {
			result.Node = previous
			break
		}
	}
	if verifyFastest(ctx, root, nodes, testURL, timeout, concurrency, result) {
		return true
	}
	result.Reason = fmt.Sprintf("偏好地区 %s 的 ChatGPT 检测失败：%s", region, result.Reason)
	return false
}

func regionCandidates(root, regionRoot C.Proxy, region string) ([]candidate, error) {
	group, ok := regionRoot.Adapter().(outboundgroup.ProxyGroup)
	if !ok {
		return nil, fmt.Errorf("地区优选组类型异常")
	}
	member := findRegionMember(group, region)
	if member == nil {
		return nil, fmt.Errorf("偏好地区 %s 没有可测速的节点", region)
	}
	prefix := []string{member.Name()}
	if regionRoot.Name() != root.Name() {
		prefix = []string{regionRoot.Name(), member.Name()}
	}
	nodes := collectCandidates(member)
	for i := range nodes {
		nodes[i].path = append(append([]string(nil), prefix...), nodes[i].path...)
	}
	return nodes, nil
}

// Select a leaf from the current preferred region only, under the service selection lock.
func SelectRanked(req Request, expected, name string) (string, error) {
	root := defaultGroup(req)
	if root == nil || len(req.Preferences) == 0 || ActiveNode(req) != expected {
		return "", fmt.Errorf("当前节点或地区偏好已变化")
	}
	regionRoot, ok := findRegionRoot(root, req.Preferences)
	if !ok {
		return "", fmt.Errorf("没有找到当前地区优选组")
	}
	nodes, err := regionCandidates(root, regionRoot, req.Preferences[0])
	if err != nil {
		return "", err
	}
	for _, item := range nodes {
		if item.node.Name() == name {
			if name != expected {
				if err := applyPath(root, item.path); err != nil {
					return "", err
				}
			}
			return groupNameForPath(root, item.path), nil
		}
	}
	return "", fmt.Errorf("节点 %s 已不在偏好地区", name)
}

func verifyFastest(
	ctx context.Context,
	root C.Proxy,
	nodes []candidate,
	testURL string,
	timeout time.Duration,
	concurrency int,
	result *Result,
) bool {
	if len(nodes) == 0 {
		result.Reason = "默认组没有可测试的节点"
		return false
	}
	ranked, checked := measureAll(ctx, nodes, testURL, timeout, concurrency)
	result.Checked = checked
	result.Passed = len(ranked)
	if len(ranked) == 0 {
		result.Reason = fmt.Sprintf("%d 个候选节点均未在 %s 内返回 HTTP 200", checked, timeout)
		return false
	}
	best, delay := ranked[0].node, ranked[0].delay
	for _, item := range ranked {
		result.Ranked = append(result.Ranked, RankedNode{Name: item.node.node.Name(), Delay: item.delay})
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
				result = append(result, candidate{node: node, path: append([]string(nil), path...)})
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
type measuredCandidate struct {
	node  candidate
	delay uint16
}

func measureAll(
	ctx context.Context,
	nodes []candidate,
	testURL string,
	timeout time.Duration,
	concurrency int,
) ([]measuredCandidate, int) {
	sem := make(chan struct{}, concurrency)
	var wg sync.WaitGroup
	var mu sync.Mutex
	var ranked []measuredCandidate
	checked := 0
	seen := make(map[string]bool)

	for index := range nodes {
		item := nodes[index]
		if seen[item.node.Name()] {
			continue
		}
		seen[item.node.Name()] = true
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
			ranked = append(ranked, measuredCandidate{item, delay})
		}(item)
	}
	wg.Wait()

	sort.Slice(ranked, func(i, j int) bool {
		if ranked[i].delay == ranked[j].delay {
			return ranked[i].node.node.Name() < ranked[j].node.node.Name()
		}
		return ranked[i].delay < ranked[j].delay
	})
	return ranked, checked
}

// measure 对单个节点执行一次 ChatGPT 检测。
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

// Recheck verifies the active route without running selection again.
func Recheck(req Request, expectedNode string) error {
	root := defaultGroup(req)
	if root == nil || req.Mode == "direct" || !isTestableNode(root) {
		return nil
	}
	leaf, ok := activeLeaf(root)
	if !ok || leaf.Name() != expectedNode {
		return fmt.Errorf("ChatGPT 复测时实际出站节点已变化")
	}
	transport := &http.Transport{
		DialContext: func(_ context.Context, _, address string) (net.Conn, error) {
			return inner.HandleTcp(inner.GetTunnel(), address, root.Name())
		},
		DisableKeepAlives: true,
	}
	client := &http.Client{
		Transport:     transport,
		Timeout:       recheckTimeout,
		CheckRedirect: func(_ *http.Request, _ []*http.Request) error { return http.ErrUseLastResponse },
	}
	response, err := client.Get(TestURL)
	if err != nil {
		return fmt.Errorf("ChatGPT 连接复测失败：%w", err)
	}
	defer response.Body.Close()
	var body struct {
		ConsentRequired *bool `json:"cookie_consent_required"`
	}
	if response.StatusCode != http.StatusOK ||
		json.NewDecoder(io.LimitReader(response.Body, 8192)).Decode(&body) != nil || body.ConsentRequired == nil {
		return fmt.Errorf("ChatGPT 未返回有效响应")
	}
	leaf, ok = activeLeaf(root)
	if !ok || leaf.Name() != expectedNode {
		return fmt.Errorf("ChatGPT 复测时实际出站节点已变化")
	}
	return nil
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

// ActiveNode reports the currently selected leaf along the same route used by Verify.
func ActiveNode(req Request) string {
	if req.Mode == "direct" {
		return ""
	}
	root := defaultGroup(req)
	if root == nil {
		return ""
	}
	if leaf, ok := activeLeaf(root); ok {
		return leaf.Name()
	}
	return ""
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
