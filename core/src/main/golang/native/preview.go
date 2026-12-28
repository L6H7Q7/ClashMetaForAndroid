package main

//#include "bridge.h"
import "C"

import (
	"cfa/native/config"
	"cfa/native/connection"
	"context"
	Ct "github.com/metacubex/mihomo/constant"
	"sync"
)

// Only one foreground picker. Never install a preview into the live tunnel.
var picker struct {
	sync.Mutex
	id     string
	ctx    context.Context
	cancel context.CancelFunc
	nodes  []Ct.Proxy
}

//export openPicker
func openPicker(path, session C.c_string) *C.char {
	raw, err := config.UnmarshalAndPatch(C.GoString(path))
	if err != nil {
		return nil
	}
	config.UseCachedProxyProviders(raw)
	parsed, err := config.Parse(raw)
	if err != nil {
		return nil
	}
	nodes, err := connection.PreviewNodes(connection.Request{Mode: raw.Mode.String(), Rules: parsed.Rules, Proxies: parsed.Proxies})
	if err != nil {
		return nil
	}
	names := make([]string, len(nodes))
	for i, p := range nodes {
		names[i] = p.Name()
	}
	picker.Lock()
	defer picker.Unlock()
	if picker.cancel != nil {
		picker.cancel()
	}
	picker.id = C.GoString(session)
	picker.nodes = nodes
	picker.ctx, picker.cancel = context.WithCancel(context.Background())
	return marshalJson(names)
}

//export probePicker
func probePicker(session C.c_string, index C.int) C.int {
	picker.Lock()
	if picker.id != C.GoString(session) || int(index) >= len(picker.nodes) {
		picker.Unlock()
		return -1
	}
	if index < 0 {
		if picker.cancel != nil {
			picker.cancel()
		}
		picker.nodes = nil
		picker.id = ""
		picker.Unlock()
		return 0
	}
	node, ctx := picker.nodes[index], picker.ctx
	picker.Unlock()
	return C.int(connection.PreviewDelay(ctx, node))
}
