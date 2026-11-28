package libcore

import "libcore/protocol/tailcat"

// SetTailcatOutboundEnabled turns the tailcat outbound on or off for every core of this process. Off is the
// default: a configuration with a tailcat outbound, generated or custom, then fails to build with a fixed error.
// The app turns it on once at core init, before any configuration is built or checked; it refuses hand-written
// tailcat outbounds itself outside debug builds.
func SetTailcatOutboundEnabled(enabled bool) {
	tailcat.SetEnabled(enabled)
}

// SetTailcatHeld holds or opens the tailcat outbound tagged tag in every core of this process. While held its
// connections and its sidecar's lookups are refused at once with a fixed error, before its socket is touched: the
// app holds a profile on a package change that may have moved one of its grants, before it stops the sidecar.
func SetTailcatHeld(tag string, held bool) {
	tailcat.SetHeld(tag, held)
}
