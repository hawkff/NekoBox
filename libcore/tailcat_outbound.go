package libcore

import "libcore/protocol/tailcat"

// SetTailcatOutboundEnabled turns the tailcat outbound on or off for every core of this process. Off is the
// default: a configuration with a tailcat outbound, generated or custom, then fails to build with a fixed error.
// The app turns it on once at core init, before any configuration is built or checked; it refuses hand-written
// tailcat outbounds itself outside debug builds.
func SetTailcatOutboundEnabled(enabled bool) {
	tailcat.SetEnabled(enabled)
}
