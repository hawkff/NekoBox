package libcore

import "libcore/protocol/tailcat"

// SetTailcatOutboundEnabled turns the tailcat outbound on or off for every core of this process. Off is the
// default: a configuration with a tailcat outbound, generated or custom, then fails to build with a fixed error.
// The app calls it once at core init, before any configuration is built or checked, with BuildConfig.DEBUG.
func SetTailcatOutboundEnabled(enabled bool) {
	tailcat.SetEnabled(enabled)
}
