package autoselect

import (
	"cmp"
	"context"
	"io"
	"net"
	"slices"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/urltest"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/protocol/group"
	"github.com/sagernet/sing/common/bufio"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/json/badoption"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
	"github.com/sagernet/sing/service/pause"
)

const Type = "auto-selector"

type Options struct {
	Outbounds []string           `json:"outbounds" reference:"outbound"`
	Tiers     [][]string         `json:"tiers,omitempty"`
	Balance   bool               `json:"balance,omitempty"`
	URL       string             `json:"url,omitempty"`
	Interval  badoption.Duration `json:"interval,omitempty"`
}

func RegisterOutbound(registry *outbound.Registry) {
	outbound.Register[Options](registry, Type, NewOutbound)
}

var (
	_ adapter.OutboundGroup           = (*Outbound)(nil)
	_ adapter.InterfaceUpdateListener = (*Outbound)(nil)
)

type Outbound struct {
	outbound.Adapter
	options Options
	manager adapter.OutboundManager
	logger  log.ContextLogger
	history *urltest.HistoryStorage
	pause   pause.Manager
	refresh chan struct{}
	recheck chan adapter.Outbound

	mu          sync.Mutex
	ctx         context.Context
	members     map[string]*member
	cancelCheck context.CancelFunc
	checked     bool
	next        map[string]int
}

type member struct {
	adapter.Outbound
	uplink, downlink atomic.Int64
	lastRecheck      time.Time
	retryUDP         time.Time
}

func NewOutbound(ctx context.Context, _ adapter.Router, logger log.ContextLogger, tag string, options Options) (adapter.Outbound, error) {
	if len(options.Outbounds) == 0 || options.Interval < 0 {
		return nil, E.New("missing outbounds or invalid interval")
	}
	if options.Interval == 0 {
		options.Interval = badoption.Duration(C.DefaultURLTestInterval)
	}
	if options.Tiers == nil {
		options.Tiers = [][]string{options.Outbounds}
	}
	remaining := make(map[string]bool, len(options.Outbounds))
	for _, name := range options.Outbounds {
		if name == "" || name == tag || remaining[name] {
			return nil, E.New("invalid or duplicate outbound: ", name)
		}
		remaining[name] = true
	}
	for _, tier := range options.Tiers {
		if len(tier) == 0 {
			return nil, E.New("empty priority tier")
		}
		for _, name := range tier {
			if !remaining[name] {
				return nil, E.New("unknown or repeated tier member: ", name)
			}
			delete(remaining, name)
		}
	}
	if len(remaining) != 0 {
		return nil, E.New("missing priority tier for outbound")
	}
	return &Outbound{
		Adapter: outbound.NewAdapter(Type, tag, []string{N.NetworkTCP, N.NetworkUDP}, options.Outbounds),
		options: options,
		manager: service.FromContext[adapter.OutboundManager](ctx),
		logger:  logger,
		history: service.PtrFromContext[urltest.HistoryStorage](ctx),
		pause:   service.FromContext[pause.Manager](ctx),
		refresh: make(chan struct{}, 1),
		next:    make(map[string]int),
		recheck: make(chan adapter.Outbound, 1),
	}, nil
}

func (s *Outbound) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	switch stage {
	case adapter.StartStateStart:
		if s.manager == nil || s.history == nil || s.pause == nil {
			return E.New("missing auto-selector services")
		}
		members := make(map[string]*member, len(s.All()))
		for _, tag := range s.All() {
			detour, ok := s.manager.Outbound(tag)
			if !ok {
				return E.New("outbound not found: ", tag)
			}
			members[tag] = &member{Outbound: detour}
		}
		s.mu.Lock()
		s.ctx, s.members = scope.Context(), members
		s.mu.Unlock()
	case adapter.StartStateStarted:
		callback := s.pause.RegisterCallback(func(int) { s.requestCheck() })
		s.requestCheck()
		done := make(chan struct{})
		go func() {
			defer close(done)
			s.checkLoop()
		}()
		scope.Add(func() error {
			s.pause.UnregisterCallback(callback)
			<-done
			return nil
		})
	}
	return nil
}

func (s *Outbound) InterfaceUpdated(ctx context.Context) {
	if ctx.Err() == nil {
		s.requestCheck()
	}
}

func (s *Outbound) requestCheck() {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.cancelCheck != nil {
		s.cancelCheck()
	}
	select {
	case s.refresh <- struct{}{}:
	default:
	}
}

// Probe even when no member can accept traffic: otherwise an outage would be permanent.
func (s *Outbound) checkLoop() {
	members := make([]adapter.Outbound, 0, len(s.All()))
	for _, tag := range s.All() {
		members = append(members, s.members[tag].Outbound)
	}
	interval := s.options.Interval.Build()
	timer := time.NewTimer(interval)
	defer timer.Stop()
	for {
		targets := members
		full := true
		select {
		case m := <-s.recheck:
			targets = []adapter.Outbound{m}
			full = false
		case <-s.ctx.Done():
			return
		case <-s.refresh:
		case <-timer.C:
		}
		s.mu.Lock()
		if s.pause.IsPaused() || s.ctx.Err() != nil {
			s.mu.Unlock()
			continue
		}
		ctx, cancel := context.WithCancel(s.ctx)
		s.cancelCheck = cancel
		s.mu.Unlock()
		group.URLTestOutbounds(ctx, s.manager, s.history, s.logger, targets, s.options.URL, interval, true)
		s.mu.Lock()
		if full && ctx.Err() == nil {
			s.checked = true
		}
		s.cancelCheck = nil
		s.mu.Unlock()
		cancel()
		if full {
			timer.Reset(interval)
		}
	}
}

func (s *Outbound) All() []string { return s.Dependencies() }

// Existing flows stay on their original server across rotations and failover.
func (s *Outbound) AttachConnection(io.Closer) func() { return func() {} }

func (s *Outbound) QueryStats(tag, direction string) int64 {
	s.mu.Lock()
	member := s.members[tag]
	s.mu.Unlock()
	if member == nil {
		return 0
	}
	switch direction {
	case "uplink":
		return member.uplink.Swap(0)
	case "downlink":
		return member.downlink.Swap(0)
	default:
		return 0
	}
}

func (s *Outbound) pick(network string, advance bool) *member {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.ctx == nil || s.ctx.Err() != nil || network != N.NetworkTCP && network != N.NetworkUDP {
		return nil
	}
	// Allow unmeasured members only until the first complete sweep.
	var fallback, best, deferredUDP *member
	now := time.Now()
	var delay uint16
	for _, tier := range s.options.Tiers {
		for i := range tier {
			index := (s.next[network] + i) % len(tier)
			member := s.members[tier[index]]
			if !slices.Contains(member.Network(), network) {
				continue
			}
			tag := group.RealTag(member.Outbound, network)
			if tag == "" {
				continue
			}
			history := s.history.LoadURLTestHistory(tag)
			if history == nil && s.checked {
				continue
			}
			// A UDP failure should prefer another member, not disable the only available path.
			if network == N.NetworkUDP && now.Before(member.retryUDP) {
				if deferredUDP == nil {
					deferredUDP = member
				}
				continue
			}
			if history == nil {
				if fallback == nil {
					fallback = member
				}
				continue
			}
			if s.options.Balance {
				if advance {
					s.next[network] = (index + 1) % len(tier)
				}
				return member
			}
			if best == nil || history.Delay < delay {
				best, delay = member, history.Delay
			}
		}
		if best != nil {
			return best
		}
	}
	return cmp.Or(fallback, deferredUDP)
}

// The router unwraps groups before dialing. As in Throne's auto-selector,
// expose the member tag for inspection but choose the server at dial time.
func (s *Outbound) Selected(network string) adapter.Outbound {
	member := s.pick(N.NetworkName(network), false)
	if member == nil {
		return nil
	}
	return &preview{member.Outbound, s}
}

type preview struct {
	adapter.Outbound
	selector *Outbound
}

func (p *preview) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	return p.selector.DialContext(ctx, network, destination)
}

func (p *preview) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return p.selector.ListenPacket(ctx, destination)
}

func (s *Outbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	return open(ctx, s, N.NetworkName(network), func(ctx context.Context, m *member) (net.Conn, error) {
		conn, err := m.DialContext(ctx, network, destination)
		if err != nil {
			return nil, err
		}
		return bufio.NewInt64CounterConn(conn, []*atomic.Int64{&m.downlink}, []*atomic.Int64{&m.uplink}), nil
	})
}

func (s *Outbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return open(ctx, s, N.NetworkUDP, func(ctx context.Context, m *member) (net.PacketConn, error) {
		conn, err := m.ListenPacket(ctx, destination)
		if err != nil {
			return nil, err
		}
		counted := bufio.NewInt64CounterPacketConn(bufio.NewPacketConn(conn), []*atomic.Int64{&m.downlink}, nil, []*atomic.Int64{&m.uplink}, nil)
		return bufio.NewNetPacketConn(counted), nil
	})
}

func open[T io.Closer](ctx context.Context, s *Outbound, network string, dial func(context.Context, *member) (T, error)) (T, error) {
	var zero T
	if err := ctx.Err(); err != nil {
		return zero, err
	}
	if network != N.NetworkTCP && network != N.NetworkUDP {
		return zero, N.ErrUnknownNetwork
	}
	member := s.pick(network, true)
	if member == nil {
		return zero, E.New("no available ", network, " outbound in ", s.Tag())
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	stop := context.AfterFunc(s.ctx, cancel)
	defer stop()
	conn, err := dial(ctx, member)
	if canceled := cmp.Or(ctx.Err(), s.ctx.Err()); canceled != nil {
		if err == nil {
			conn.Close()
		}
		return zero, canceled
	}
	if err != nil && !E.IsClosedOrCanceled(err) && !s.pause.IsPaused() {
		// A refused destination says nothing about proxy health. Only an independent
		// probe can retire the member. Coalesce failures without delaying full sweeps.
		s.mu.Lock()
		if network == N.NetworkUDP {
			// A successful HTTP probe cannot prove that UDP association works.
			member.retryUDP = time.Now().Add(C.TCPTimeout)
		} else if s.checked && time.Since(member.lastRecheck) >= C.TCPTimeout {
			select {
			case s.recheck <- member.Outbound:
				member.lastRecheck = time.Now()
			default:
			}
		}
		s.mu.Unlock()
	}
	return conn, err
}
