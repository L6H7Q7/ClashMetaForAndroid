package main

//#include "bridge.h"
import "C"

import (
	"runtime"
	"unsafe"

	"cfa/native/config"
	"cfa/native/tunnel"
	"github.com/dlclark/regexp2"
	"github.com/metacubex/mihomo/adapter/outboundgroup"
	Ct "github.com/metacubex/mihomo/constant"
)

type previewGroup struct {
	Name  string             `json:"name"`
	Group *tunnel.ProxyGroup `json:"group"`
}

//export previewProxyGroups
func previewProxyGroups(path C.c_string, excludeNotSelectable C.int) *C.char {
	raw, err := config.UnmarshalAndPatch(C.GoString(path))
	if err != nil {
		return nil
	}

	// Preview only locally available provider data. Initializing an HTTP provider
	// would start its refresh and health-check loops even with the VPN stopped.
	config.UseCachedProxyProviders(raw)
	order := make([]string, 0, len(raw.ProxyGroup)+1)
	if raw.Mode.String() == "global" {
		order = append(order, "GLOBAL")
	}
	for _, group := range raw.ProxyGroup {
		if name, ok := group["name"].(string); ok && name != "GLOBAL" {
			order = append(order, name)
		}
	}

	parsed, err := config.Parse(raw)
	if err != nil {
		return nil
	}

	subtitle, _ := regexp2.Compile(raw.ClashForAndroid.UiSubtitlePattern, 0)
	if raw.ClashForAndroid.UiSubtitlePattern == "" {
		subtitle = nil
	}
	result := make([]previewGroup, 0, len(order))
	for _, name := range order {
		proxy := parsed.Proxies[name]
		if proxy == nil {
			continue
		}
		group, ok := proxy.Adapter().(outboundgroup.ProxyGroup)
		if !ok || group.Hidden() || (excludeNotSelectable != 0 && proxy.Type() != Ct.Selector) {
			continue
		}
		result = append(result, previewGroup{name, tunnel.DescribeProxyGroup(proxy, tunnel.Default, subtitle)})
	}
	return marshalJson(result)
}

type remoteValidCallback struct {
	callback unsafe.Pointer
}

func (r *remoteValidCallback) reportStatus(json string) {
	C.fetch_report(r.callback, marshalString(json))
}

type ageKeyPair struct {
	SecretKey string `json:"secretKey"`
	PublicKey string `json:"publicKey"`
}

//export fetchAndValid
func fetchAndValid(callback unsafe.Pointer, path, url C.c_string, force C.int) {
	go func(path, url string, callback unsafe.Pointer) {
		cb := &remoteValidCallback{callback: callback}

		err := config.FetchAndValid(path, url, force != 0, cb.reportStatus)

		C.fetch_complete(callback, marshalString(err))

		C.release_object(callback)

		runtime.GC()
	}(C.GoString(path), C.GoString(url), callback)
}

//export load
func load(completable unsafe.Pointer, path C.c_string, waitForRegion C.int) {
	go func(path string, waitForRegion bool) {
		C.complete(completable, marshalString(config.Load(path, waitForRegion)))

		C.release_object(completable)

		runtime.GC()
	}(C.GoString(path), waitForRegion != 0)
}

//export readOverride
func readOverride(slot C.int) *C.char {
	return C.CString(config.ReadOverride(config.OverrideSlot(slot)))
}

//export writeOverride
func writeOverride(slot C.int, content C.c_string) {
	c := C.GoString(content)

	config.WriteOverride(config.OverrideSlot(slot), c)
}

//export clearOverride
func clearOverride(slot C.int) {
	config.ClearOverride(config.OverrideSlot(slot))
}

//export setAgeSecretKey
func setAgeSecretKey(key C.c_string) {
	if key == nil {
		config.SetGlobalSecretKeys()
		return
	}

	k := C.GoString(key)
	config.SetGlobalSecretKeys(k)
}

//export genX25519KeyPair
func genX25519KeyPair() *C.char {
	secretKey, publicKey, err := config.GenX25519KeyPair()
	if err != nil {
		return nil
	}

	return marshalJson(ageKeyPair{SecretKey: secretKey, PublicKey: publicKey})
}

//export genHybridKeyPair
func genHybridKeyPair() *C.char {
	secretKey, publicKey, err := config.GenHybridKeyPair()
	if err != nil {
		return nil
	}

	return marshalJson(ageKeyPair{SecretKey: secretKey, PublicKey: publicKey})
}

//export veritySecretKeys
func veritySecretKeys(secretKeys C.c_string) C.int {
	if config.VeritySecretKeys(C.GoString(secretKeys)) != nil {
		return 0
	}

	return 1
}

//export toPublicKeys
func toPublicKeys(secretKeys C.c_string) *C.char {
	publicKeys, err := config.ToPublicKeys(C.GoString(secretKeys))
	if err != nil {
		return nil
	}

	return marshalJson(publicKeys)
}

//export verityPublicKeys
func verityPublicKeys(publicKeys C.c_string) C.int {
	if config.VerityPublicKeys(C.GoString(publicKeys)) != nil {
		return 0
	}

	return 1
}
