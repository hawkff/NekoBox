//go:build !race

package xray

import "testing"

// The sing-vmess test server uses uintptr arithmetic in extractTLSInfo that fails
// checkptr under -race. The client TLS and certificate tests run in both modes.
func TestVisionInterop(t *testing.T) {
	testOutboundInterop(t, "vision")
}
