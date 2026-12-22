package libcore

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/netip"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	R "github.com/sagernet/sing-box/route/rule"
	"github.com/sagernet/sing-tun"
	N "github.com/sagernet/sing/common/network"
)

const firewallEventLimit = 512

// firewallPolicy is the appBlocks JSON. Every key is optional; uids and routed keep their
// original meaning.
type firewallPolicy struct {
	UIDs       []int32             `json:"uids"`
	Routed     []netip.Prefix      `json:"routed"`
	Wifi       []int32             `json:"wifi"`
	Mobile     []int32             `json:"mobile"`
	Isolated   []int32             `json:"isolated"`
	Trusted    map[string][]string `json:"trusted"`
	Exempt     []int32             `json:"exempt"`
	Temporary  map[string]int64    `json:"temporary"`
	NewApps    []int32             `json:"newApps"`
	Known      []int32             `json:"known"`
	Lock       bool                `json:"lock"`
	Background bool                `json:"background"`
	Lockdown   bool                `json:"lockdown"`
	Unknown    bool                `json:"unknown"`
	StrictDNS  bool                `json:"strictDns"`
	History    bool                `json:"history"`
	BlockNew   bool                `json:"blockNew"`
	BlockHTTP  bool                `json:"blockHttp"`
	BlockUDP   bool                `json:"blockUdp"`
}

type firewallNetwork uint8

const (
	firewallNetworkUnknown firewallNetwork = iota
	firewallNetworkWifi
	firewallNetworkMobile
	firewallNetworkOther
)

type firewallState struct {
	network firewallNetwork
	locked  bool
	visible []int32
}

// firewallTrust is one isolated app's allowed destinations.
type firewallTrust struct {
	prefixes []netip.Prefix
	hosts    map[string]bool
	suffixes []string // ".example.com" for "*.example.com"
}

// firewallFlow is what a decision reads from a flow before any sniffing: the domain only ever
// comes from FakeIP or the resolver's reverse mapping, never from a sniffed name.
type firewallFlow struct {
	uid     int32
	tun     bool
	network string
	addr    netip.Addr
	port    uint16
	domain  string
}

type firewallEvent struct {
	Time     int64  `json:"time"`
	UID      int32  `json:"uid"`
	Packages string `json:"packages,omitempty"`
	IP       string `json:"ip"`
	Domain   string `json:"domain"`
	Port     uint16 `json:"port"`
	Network  string `json:"network"`
	Reason   string `json:"reason"`
}

// firewall enforces the policy at the head of the route rules. The policy is fixed for the life
// of the core; only the device state changes, through SetFirewallState.
type firewall struct {
	apps, newApps, known, wifi, mobile, isolated, exempt map[int32]bool
	trusted                                              map[int32]*firewallTrust
	temporary                                            map[int32]int64

	lock, background, lockdown, unknown, strictDNS, history, blockNew, blockHTTP, blockUDP bool
	// head: the policy denies something, so a rule at the head of the route rules is needed.
	head bool

	state atomic.Pointer[firewallState]

	eventAccess    sync.Mutex
	events         []firewallEvent
	historyStopped atomic.Bool

	entryAccess sync.Mutex
	entries     map[*firewallEntry]struct{}
	expiry      *time.Timer
	stopped     bool
}

func firewallUIDs(list []int32) (map[int32]bool, error) {
	if len(list) == 0 {
		return nil, nil
	}
	set := make(map[int32]bool, len(list))
	for _, uid := range list {
		if dnsAppUID(uid) == -1 {
			return nil, errors.New("invalid VPN app UID")
		}
		set[uid] = true
	}
	return set, nil
}

func firewallKeyUID(key string) (int32, error) {
	uid, err := strconv.ParseInt(key, 10, 32)
	if err != nil || dnsAppUID(int32(uid)) == -1 {
		return 0, errors.New("invalid VPN app UID")
	}
	return int32(uid), nil
}

func newFirewallTrust(destinations []string) (*firewallTrust, error) {
	trust := &firewallTrust{hosts: make(map[string]bool)}
	for _, destination := range destinations {
		if prefix, err := netip.ParsePrefix(destination); err == nil {
			// Flows carry unmapped addresses; a network inside ::ffff:0:0/96 names IPv4 ones.
			if addr := prefix.Addr(); addr.Is4In6() {
				if prefix = netip.PrefixFrom(addr.Unmap(), prefix.Bits()-96); !prefix.IsValid() {
					return nil, errors.New("invalid trusted destination")
				}
			}
			trust.prefixes = append(trust.prefixes, prefix.Masked())
		} else if addr, err := netip.ParseAddr(destination); err == nil {
			addr = addr.Unmap()
			trust.prefixes = append(trust.prefixes, netip.PrefixFrom(addr, addr.BitLen()))
		} else if suffix, wildcard := strings.CutPrefix(destination, "*."); wildcard && dnsFilterName(suffix) != "" {
			trust.suffixes = append(trust.suffixes, "."+dnsFilterName(suffix))
		} else if name := dnsFilterName(destination); name != "" {
			trust.hosts[name] = true
		} else {
			return nil, errors.New("invalid trusted destination")
		}
	}
	return trust, nil
}

func newFirewall(policy firewallPolicy) (*firewall, error) {
	f := &firewall{
		lock: policy.Lock, background: policy.Background, lockdown: policy.Lockdown, unknown: policy.Unknown,
		strictDNS: policy.StrictDNS, history: policy.History, blockNew: policy.BlockNew, blockHTTP: policy.BlockHTTP, blockUDP: policy.BlockUDP,
	}
	var err error
	for _, set := range []struct {
		target *map[int32]bool
		list   []int32
	}{
		{&f.apps, policy.UIDs}, {&f.newApps, policy.NewApps}, {&f.known, policy.Known}, {&f.wifi, policy.Wifi},
		{&f.mobile, policy.Mobile}, {&f.isolated, policy.Isolated}, {&f.exempt, policy.Exempt},
	} {
		if *set.target, err = firewallUIDs(set.list); err != nil {
			return nil, err
		}
	}
	for key, destinations := range policy.Trusted {
		uid, err := firewallKeyUID(key)
		if err != nil {
			return nil, err
		}
		trust, err := newFirewallTrust(destinations)
		if err != nil {
			return nil, err
		}
		if f.trusted == nil {
			f.trusted = make(map[int32]*firewallTrust)
		}
		f.trusted[uid] = trust
	}
	now := time.Now().UnixMilli()
	for key, expiry := range policy.Temporary {
		uid, err := firewallKeyUID(key)
		if err != nil {
			return nil, err
		}
		if expiry > now {
			if f.temporary == nil {
				f.temporary = make(map[int32]int64)
			}
			f.temporary[uid] = expiry
		}
	}
	f.head = len(f.apps)+len(f.newApps)+len(f.wifi)+len(f.mobile)+len(f.isolated) > 0 ||
		f.lock || f.background || f.lockdown || f.unknown || f.strictDNS || f.blockNew || f.blockHTTP || f.blockUDP
	if !f.head && !f.history {
		return nil, errors.New("invalid VPN app selection")
	}
	// Until the first SetFirewallState, the network is unknown and no app is in the foreground.
	f.state.Store(&firewallState{})
	return f, nil
}

func firewallUID(metadata *adapter.InboundContext) int32 {
	if metadata.ProcessInfo != nil && metadata.ProcessInfo.UserId >= 0 {
		return metadata.ProcessInfo.UserId
	}
	return -1
}

// newFirewallFlow reads metadata as the router prepared it for the first rule.
func newFirewallFlow(metadata *adapter.InboundContext) firewallFlow {
	flow := firewallFlow{
		uid: firewallUID(metadata), tun: metadata.InboundType == C.TypeTun, network: metadata.Network,
		port: metadata.Destination.Port, domain: metadata.Domain,
	}
	if metadata.Destination.IsFqdn() {
		flow.domain = metadata.Destination.Fqdn
	} else {
		flow.addr = metadata.Destination.Addr.Unmap()
	}
	return flow
}

func (t *firewallTrust) hasNames() bool {
	return t != nil && (len(t.hosts) > 0 || len(t.suffixes) > 0)
}

func (t *firewallTrust) allows(flow firewallFlow) bool {
	if t == nil {
		return false
	}
	if flow.addr.IsValid() {
		for _, prefix := range t.prefixes {
			if prefix.Contains(flow.addr) {
				return true
			}
		}
	}
	if flow.domain == "" {
		return false
	}
	name := strings.ToLower(strings.TrimSuffix(flow.domain, "."))
	if t.hosts[name] {
		return true
	}
	for _, suffix := range t.suffixes {
		if strings.HasSuffix(name, suffix) {
			return true
		}
	}
	return false
}

func (f *firewall) permitted(uid int32, now int64) bool {
	expiry, ok := f.temporary[uid]
	return ok && now < expiry
}

// An unknown network denies both lists, so a transport rule holds while the signals start.
func (f *firewall) denyNetwork(uid int32, state *firewallState) string {
	if f.wifi[uid] && (state.network == firewallNetworkWifi || state.network == firewallNetworkUnknown) {
		return "wifi"
	}
	if f.mobile[uid] && (state.network == firewallNetworkMobile || state.network == firewallNetworkUnknown) {
		return "mobile"
	}
	return ""
}

// An empty visibility snapshot fails closed for apps, not system UIDs.
func (f *firewall) denyDevice(uid int32, state *firewallState) string {
	if f.lock && state.locked {
		return "locked"
	}
	if f.background && dnsAppUID(uid) != -1 && !slices.Contains(state.visible, uid) {
		return "background"
	}
	return ""
}

// deny returns the reason the flow is refused, or "" to let the route rules decide.
func (f *firewall) deny(flow firewallFlow, state *firewallState) string {
	uid := flow.uid
	if f.temporary != nil && f.permitted(uid, time.Now().UnixMilli()) {
		return ""
	}
	if f.apps[uid] {
		return "app"
	}
	if !flow.tun {
		return ""
	}
	if f.newApps[uid] || f.blockNew && dnsAppUID(uid) != -1 && !f.known[uid] {
		return "new"
	}
	if reason := f.denyNetwork(uid, state); reason != "" {
		return reason
	}
	if f.isolated[uid] && !f.trusted[uid].allows(flow) {
		// applyAppBlocks installs an explicit DNS hijack for this exception.
		if flow.port != 53 || !f.trusted[uid].hasNames() || (flow.network != N.NetworkTCP && flow.network != N.NetworkUDP) {
			return "isolate"
		}
	}
	if f.exempt[uid] {
		return ""
	}
	if f.lockdown {
		return "lockdown"
	}
	if f.unknown && uid < 0 {
		return "unknown"
	}
	if reason := f.denyDevice(uid, state); reason != "" {
		return reason
	}
	if f.strictDNS && flow.domain == "" && flow.port != 53 {
		return "dns"
	}
	if f.blockHTTP && flow.network == N.NetworkTCP && flow.port == 80 {
		return "http"
	}
	if f.blockUDP && flow.network == N.NetworkUDP && flow.port != 53 && !(flow.port == 123 && uid >= 0 && uid%100000 < 10000) {
		return "udp"
	}
	return ""
}

func (f *firewall) record(metadata *adapter.InboundContext, reason string) {
	if !f.history || f.historyStopped.Load() {
		return
	}
	f.eventAccess.Lock()
	full := len(f.events) >= firewallEventLimit
	f.eventAccess.Unlock()
	if full {
		return
	}
	event := firewallEvent{
		Time: time.Now().UnixMilli(), UID: firewallUID(metadata), Domain: metadata.Domain,
		Port: metadata.Destination.Port, Network: metadata.Network, Reason: reason,
	}
	if owner := metadata.ProcessInfo; owner != nil && event.UID >= 0 {
		event.Packages = strings.Join(owner.AndroidPackageNames, ", ")
	}
	if metadata.Destination.IsFqdn() {
		event.Domain = metadata.Destination.Fqdn
	}
	if addr := metadata.Destination.Addr; addr.IsValid() {
		event.IP = addr.Unmap().String()
	} else if addr := metadata.OverriddenAddress; addr.IsValid() {
		event.IP = addr.Unmap().String()
	}
	f.eventAccess.Lock()
	if !f.historyStopped.Load() && len(f.events) < firewallEventLimit {
		f.events = append(f.events, event)
	}
	f.eventAccess.Unlock()
}

func (f *firewall) drain() []firewallEvent {
	f.eventAccess.Lock()
	defer f.eventAccess.Unlock()
	events := f.events
	f.events = nil
	return events
}

// firewallRule replaces the match of the reject rule applyAppBlocks puts at the head.
type firewallRule struct {
	adapter.Rule
	firewall *firewall
}

func (r *firewallRule) Match(metadata *adapter.InboundContext) bool {
	reason := r.firewall.deny(newFirewallFlow(metadata), r.firewall.state.Load())
	if reason == "" {
		return false
	}
	r.firewall.record(metadata, reason)
	return true
}

func (r *firewallRule) String() string {
	return "firewall"
}

// firewallRouteReject records the flows an ordinary reject rule refuses.
type firewallRouteReject struct {
	adapter.Rule
	firewall *firewall
}

func (r *firewallRouteReject) Match(metadata *adapter.InboundContext) bool {
	if !r.Rule.Match(metadata) {
		return false
	}
	r.firewall.record(metadata, "route")
	return true
}

// install wraps the route rules in place, before the router starts: Rules returns the router's
// own slice. Without the head rule the policy cannot be enforced, and the core must not start.
func (f *firewall) install(router adapter.Router) error {
	rules := router.Rules()
	if f.head {
		if len(rules) == 0 || rules[0].Action().Type() != C.RuleActionTypeReject {
			return errors.New("cannot install the VPN firewall")
		}
		rules[0] = &firewallRule{Rule: rules[0], firewall: f}
	}
	if f.history {
		for i, rule := range rules {
			if _, isReject := rule.Action().(*R.RuleActionReject); isReject && !(f.head && i == 0) {
				rules[i] = &firewallRouteReject{Rule: rule, firewall: f}
			}
		}
	}
	if f.head && (len(f.wifi)+len(f.mobile)+len(f.temporary) > 0 || f.lock || f.background) {
		f.entries = make(map[*firewallEntry]struct{})
		router.AppendTracker(f)
		f.scheduleExpiry()
	}
	return nil
}

// setState applies the device state and closes the live connections it now denies.
func (f *firewall) setState(network string, locked bool, visible string) {
	state := &firewallState{locked: locked}
	if f.background && visible != "" {
		for part := range strings.SplitSeq(visible, ",") {
			uid, err := firewallKeyUID(part)
			if err != nil {
				state.visible = nil
				break
			}
			state.visible = append(state.visible, uid)
		}
	}
	switch network {
	case "wifi":
		state.network = firewallNetworkWifi
	case "mobile":
		state.network = firewallNetworkMobile
	case "other":
		state.network = firewallNetworkOther
	}
	old := f.state.Swap(state)
	if old.network != state.network || old.locked != state.locked || !slices.Equal(old.visible, state.visible) {
		f.recheck()
	}
}

// firewallEntry is a live VPN connection that a state change or the end of a permit can deny.
// The rest of the policy is fixed, and the connection passed it when it was routed.
type firewallEntry struct {
	uid       int32
	permitted bool // admitted while the app had a temporary permit
	closer    io.Closer
}

func (f *firewall) closes(entry *firewallEntry, state *firewallState, now int64) bool {
	if f.permitted(entry.uid, now) {
		return false
	}
	return entry.permitted || f.denyNetwork(entry.uid, state) != "" || !f.exempt[entry.uid] && f.denyDevice(entry.uid, state) != ""
}

func (f *firewall) recheck() {
	if f.entries == nil {
		return
	}
	state := f.state.Load()
	now := time.Now().UnixMilli()
	var closing []io.Closer
	f.entryAccess.Lock()
	for entry := range f.entries {
		if f.closes(entry, state, now) {
			delete(f.entries, entry)
			closing = append(closing, entry.closer)
		}
	}
	f.entryAccess.Unlock()
	// State updates arrive on Android's main thread. A close can wait on I/O.
	if len(closing) != 0 {
		go func() {
			for _, closer := range closing {
				_ = closer.Close()
			}
		}()
	}
}

// scheduleExpiry rechecks at the next end of a permit.
func (f *firewall) scheduleExpiry() {
	now := time.Now().UnixMilli()
	var next int64
	for _, expiry := range f.temporary {
		if expiry > now && (next == 0 || expiry < next) {
			next = expiry
		}
	}
	if next == 0 {
		return
	}
	f.entryAccess.Lock()
	defer f.entryAccess.Unlock()
	if !f.stopped {
		f.expiry = time.AfterFunc(time.Duration(next-now)*time.Millisecond, func() {
			f.recheck()
			f.scheduleExpiry()
		})
	}
}

func (f *firewall) stop() {
	f.historyStopped.Store(true)
	f.drain()
	f.entryAccess.Lock()
	defer f.entryAccess.Unlock()
	f.stopped = true
	if f.expiry != nil {
		f.expiry.Stop()
	}
}

// track returns an entry for a VPN connection the state or a permit's end can deny, else nil.
func (f *firewall) track(metadata *adapter.InboundContext) *firewallEntry {
	uid := firewallUID(metadata)
	_, hasPermit := f.temporary[uid]
	if metadata.InboundType != C.TypeTun && !(hasPermit && f.apps[uid]) {
		return nil
	}
	// Sniffing or resolving can outlive a permit. Check again at admission, not
	// with a grace timer that would also kill new, legitimate connections.
	if hasPermit {
		if f.permitted(uid, time.Now().UnixMilli()) || f.deny(newFirewallFlow(metadata), f.state.Load()) != "" {
			return &firewallEntry{uid: uid, permitted: true}
		}
	}
	if !f.wifi[uid] && !f.mobile[uid] && (f.exempt[uid] || !f.lock && !(f.background && dnsAppUID(uid) != -1)) {
		return nil
	}
	return &firewallEntry{uid: uid}
}

func (f *firewall) join(entry *firewallEntry) {
	f.entryAccess.Lock()
	// A state change can run between the first rule and tracker registration.
	if f.stopped || f.closes(entry, f.state.Load(), time.Now().UnixMilli()) {
		f.entryAccess.Unlock()
		go entry.closer.Close()
		return
	}
	f.entries[entry] = struct{}{}
	f.entryAccess.Unlock()
}

func (f *firewall) leave(entry *firewallEntry) {
	f.entryAccess.Lock()
	delete(f.entries, entry)
	f.entryAccess.Unlock()
}

func (f *firewall) RoutedConnection(ctx context.Context, conn net.Conn, metadata adapter.InboundContext, matchedRule adapter.Rule, matchOutbound adapter.Outbound) net.Conn {
	entry := f.track(&metadata)
	if entry == nil {
		return conn
	}
	tracked := &firewallConn{Conn: conn, firewall: f, entry: entry}
	entry.closer = tracked
	f.join(entry)
	return tracked
}

func (f *firewall) RoutedPacketConnection(ctx context.Context, conn N.PacketConn, metadata adapter.InboundContext, matchedRule adapter.Rule, matchOutbound adapter.Outbound) N.PacketConn {
	entry := f.track(&metadata)
	if entry == nil {
		return conn
	}
	tracked := &firewallPacketConn{PacketConn: conn, firewall: f, entry: entry}
	entry.closer = tracked
	f.join(entry)
	return tracked
}

func (f *firewall) RoutedFlow(ctx context.Context, metadata adapter.InboundContext, matchedRule adapter.Rule, matchOutbound adapter.Outbound) tun.FlowTracker {
	entry := f.track(&metadata)
	if entry == nil {
		return nil
	}
	tracked := &firewallFlowTracker{firewall: f, entry: entry}
	entry.closer = tracked
	return tracked
}

type firewallConn struct {
	net.Conn
	firewall *firewall
	entry    *firewallEntry
}

func (c *firewallConn) Close() error {
	c.firewall.leave(c.entry)
	return c.Conn.Close()
}

func (c *firewallConn) Upstream() any           { return c.Conn }
func (c *firewallConn) ReaderReplaceable() bool { return true }
func (c *firewallConn) WriterReplaceable() bool { return true }

type firewallPacketConn struct {
	N.PacketConn
	firewall *firewall
	entry    *firewallEntry
}

func (c *firewallPacketConn) Close() error {
	c.firewall.leave(c.entry)
	return c.PacketConn.Close()
}

func (c *firewallPacketConn) Upstream() any           { return c.PacketConn }
func (c *firewallPacketConn) ReaderReplaceable() bool { return true }
func (c *firewallPacketConn) WriterReplaceable() bool { return true }

// firewallFlowTracker joins once the flow has a handle to close it by.
type firewallFlowTracker struct {
	firewall *firewall
	entry    *firewallEntry
	handle   tun.FlowHandle
}

func (t *firewallFlowTracker) AttachFlow(handle tun.FlowHandle) {
	t.handle = handle
	t.firewall.join(t.entry)
}
func (t *firewallFlowTracker) FlowEstablished()              {}
func (t *firewallFlowTracker) CountForward(int)              {}
func (t *firewallFlowTracker) CountReverse(int)              {}
func (t *firewallFlowTracker) CloseFlow(tun.FlowCloseReason) { t.firewall.leave(t.entry) }
func (t *firewallFlowTracker) Close() error {
	t.handle.CloseFlow()
	return nil
}

// SetFirewallState reports the underlying network (wifi, mobile, other or unknown), whether the
// device is locked and the visible app UIDs (comma-separated, empty when unknown).
func (b *BoxInstance) SetFirewallState(network string, locked bool, visibleUIDs string) {
	if b.firewall != nil {
		b.firewall.setState(network, locked, visibleUIDs)
	}
}

// StopFirewallHistory revokes consent for this core, including undrained events.
func (b *BoxInstance) StopFirewallHistory() {
	if f := b.firewall; f != nil {
		f.historyStopped.Store(true)
		f.drain()
	}
}

// DrainFirewallEvents returns and forgets the recorded denials, a JSON array of at most
// firewallEventLimit events; denials past that limit until the next drain are not kept.
func (b *BoxInstance) DrainFirewallEvents() string {
	events := []firewallEvent{}
	if b.firewall != nil {
		if drained := b.firewall.drain(); drained != nil {
			events = drained
		}
	}
	data, _ := json.Marshal(events)
	return string(data)
}
