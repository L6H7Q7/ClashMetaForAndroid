package connection

import (
	"context"
	"errors"
	C "github.com/metacubex/mihomo/constant"
)

// PreviewNodes returns the same leaves Verify can actually select. Empty means direct.
func PreviewNodes(req Request) ([]C.Proxy, error) {
	if req.Mode == "direct" {
		return nil, nil
	}
	root := defaultGroup(req)
	if root == nil {
		return nil, errors.New("没有找到默认代理组")
	}
	switch root.Type() {
	case C.Direct, C.Reject, C.RejectDrop, C.Pass, C.PassRule, C.Dns:
		return nil, nil
	}
	seen := make(map[string]bool)
	var nodes []C.Proxy
	for _, item := range collectCandidates(root) {
		if !seen[item.node.Name()] {
			seen[item.node.Name()] = true
			nodes = append(nodes, item.node)
		}
	}
	if len(nodes) == 0 {
		return nil, errors.New("没有可选节点，请更新订阅")
	}
	return nodes, nil
}

func PreviewDelay(ctx context.Context, node C.Proxy) int {
	delay, _ := measure(ctx, node, TestURL, TestTimeout)
	return int(delay)
}
