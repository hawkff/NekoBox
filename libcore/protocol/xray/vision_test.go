//go:build !race

package xray

import "testing"

// Xray v26.12.22 reads and updates TrafficState.NumberOfPacketToFilter
// concurrently during XUDP bursts. Keep the full exchange in ordinary builds.
func TestVisionInterop(t *testing.T) {
	testOutboundInterop(t, "vision")
}
