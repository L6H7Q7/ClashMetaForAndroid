package main

//#include "bridge.h"
import "C"

import (
	"fmt"
	"unsafe"

	"cfa/native/app"
	"cfa/native/config"
	"cfa/native/connection"
	"cfa/native/tunnel"
)

//export verifyConnection
func verifyConnection(expectedNode, manualGroup, manualNode, previousNode, rankedNode C.c_string) (response *C.char) {
	defer func() {
		if r := recover(); r != nil {
			response = marshalJson(connection.Result{
				Reason: fmt.Sprintf("连接验证异常：%v", r),
			})
		}
	}()

	request := connection.Request{
		Mode:         tunnel.QueryMode(),
		Rules:        tunnel.Rules(),
		Proxies:      tunnel.Proxies(),
		Preferences:  config.ReadRegionFilterList(),
		ManualGroup:  C.GoString(manualGroup),
		ManualNode:   C.GoString(manualNode),
		PreviousNode: C.GoString(previousNode),
	}
	if expected := C.GoString(expectedNode); expected != "" {
		result := connection.Result{Node: expected, OK: true}
		if target := C.GoString(rankedNode); target != "" {
			group, err := connection.SelectRanked(request, expected, target)
			if err != nil {
				return marshalJson(connection.Result{Reason: err.Error()})
			}
			result.Node, result.Group = target, group
		}
		if err := connection.Recheck(request, result.Node); err != nil {
			result.OK = false
			result.Reason = err.Error()
		}
		return marshalJson(result)
	}
	result := connection.Verify(request)

	return marshalJson(result)
}

//export queryTunnelState
func queryTunnelState() *C.char {
	mode := tunnel.QueryMode()
	node := connection.ActiveNode(connection.Request{
		Mode:    mode,
		Rules:   tunnel.Rules(),
		Proxies: tunnel.Proxies(),
	})

	response := &struct {
		Mode       string `json:"mode"`
		ActiveNode string `json:"activeNode"`
	}{Mode: mode, ActiveNode: node}

	return marshalJson(response)
}

//export queryNow
func queryNow(upload, download *C.uint64_t) {
	up, down := tunnel.Now()

	*upload = C.uint64_t(up)
	*download = C.uint64_t(down)
}

//export queryTotal
func queryTotal(upload, download *C.uint64_t) {
	up, down := tunnel.Total()

	*upload = C.uint64_t(up)
	*download = C.uint64_t(down)
}

//export queryGroupNames
func queryGroupNames(excludeNotSelectable C.int) *C.char {
	return marshalJson(tunnel.QueryProxyGroupNames(excludeNotSelectable != 0))
}

//export queryGroup
func queryGroup(name C.c_string, sortMode C.c_string) *C.char {
	n := C.GoString(name)
	s := C.GoString(sortMode)

	mode := tunnel.Default

	switch s {
	case "Title":
		mode = tunnel.Title
	case "Delay":
		mode = tunnel.Delay
	}

	response := tunnel.QueryProxyGroup(n, mode, app.SubtitlePattern())

	if response == nil {
		return nil
	}

	return marshalJson(response)
}

//export healthCheck
func healthCheck(completable unsafe.Pointer, name C.c_string) {
	go func(name string) {
		tunnel.HealthCheck(name)

		C.complete(completable, nil)
	}(C.GoString(name))
}

//export healthCheckAll
func healthCheckAll() {
	tunnel.HealthCheckAll()
}

//export patchSelector
func patchSelector(selector, name C.c_string) C.int {
	s := C.GoString(selector)
	n := C.GoString(name)

	if tunnel.PatchSelector(s, n) {
		return 1
	}

	return 0
}

//export queryProviders
func queryProviders() *C.char {
	return marshalJson(tunnel.QueryProviders())
}

//export updateProvider
func updateProvider(completable unsafe.Pointer, pType C.c_string, name C.c_string) {
	go func(pType, name string) {
		C.complete(completable, marshalString(tunnel.UpdateProvider(pType, name)))

		C.release_object(completable)
	}(C.GoString(pType), C.GoString(name))
}

//export suspend
func suspend(suspended C.int) {
	tunnel.Suspend(suspended != 0)
}
