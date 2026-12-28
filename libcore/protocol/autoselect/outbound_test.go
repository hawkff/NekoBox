package autoselect

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/urltest"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
	"github.com/sagernet/sing/service/pause"
)

type testManager struct {
	adapter.OutboundManager
	members map[string]*testMember
}

func (m testManager) Outbound(tag string) (adapter.Outbound, bool) {
	member, found := m.members[tag]
	return member, found
}

type testMember struct {
	outbound.Adapter
	calls   atomic.Int32
	offline atomic.Bool
	err     error
}

func (m *testMember) DialContext(ctx context.Context, _ string, destination M.Socksaddr) (net.Conn, error) {
	m.calls.Add(1)
	if m.offline.Load() {
		return nil, errors.New("offline")
	}
	if m.err != nil {
		return nil, m.err
	}
	if destination.Fqdn == "refused.invalid" {
		return nil, errors.New("destination refused")
	}
	if destination.Fqdn == "blocked.invalid" {
		<-ctx.Done()
		return nil, ctx.Err()
	}
	client, server := net.Pipe()
	go func() {
		defer server.Close()
		if destination.Fqdn == "data.invalid" {
			if _, err := io.ReadFull(server, make([]byte, 2)); err == nil {
				io.WriteString(server, "reply")
			}
		} else if destination.Fqdn == "probe.invalid" {
			if req, err := http.ReadRequest(bufio.NewReader(server)); err == nil {
				req.Body.Close()
				io.WriteString(server, "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n")
			}
		}
	}()
	return client, nil
}

type testPacket struct{ net.PacketConn }

func (testPacket) Close() error { return nil }

func (testPacket) ReadFrom(p []byte) (int, net.Addr, error) {
	return copy(p, "response"), &net.UDPAddr{IP: net.IPv4(192, 0, 2, 1), Port: 53}, nil
}

func (testPacket) WriteTo(p []byte, _ net.Addr) (int, error) { return len(p), nil }

func (m *testMember) ListenPacket(context.Context, M.Socksaddr) (net.PacketConn, error) {
	m.calls.Add(1)
	return testPacket{}, m.err
}

func testSelector(t *testing.T, balance bool) (*Outbound, *adapter.Scope, map[string]*testMember) {
	t.Helper()
	registry := outbound.NewRegistry()
	RegisterOutbound(registry)
	options, ok := registry.CreateOptions("auto-selector")
	if !ok {
		t.Fatal("auto-selector not registered")
	}
	if err := json.Unmarshal([]byte(`{"outbounds":["a","b","c"],"tiers":[["a","b"],["c"]],"balance":true,"url":"http://probe.invalid/","interval":"3m"}`), options); err != nil {
		t.Fatal(err)
	}
	if !balance {
		options.(*Options).Balance = false
	}
	members := make(map[string]*testMember)
	for _, tag := range []string{"a", "b", "c"} {
		members[tag] = &testMember{Adapter: outbound.NewAdapter("test", tag, []string{N.NetworkTCP, N.NetworkUDP}, nil)}
	}
	ctx := pause.WithDefaultManager(t.Context())
	ctx = service.ContextWithPtr(ctx, urltest.NewHistoryStorage())
	ctx = service.ContextWith[adapter.OutboundManager](ctx, testManager{members: members})
	logger := log.NewNOPFactory().NewLogger(Type)
	group, err := registry.CreateOutbound(ctx, nil, logger, "proxy", Type, options)
	if err != nil {
		t.Fatal(err)
	}
	s := group.(*Outbound)
	if s.Selected("tcp") != nil {
		t.Fatal("selected a member before start")
	}
	scope := adapter.NewScope(ctx, logger)
	t.Cleanup(func() { scope.Close() })
	if err := s.Start(adapter.StartStateStart, scope); err != nil {
		t.Fatal(err)
	}
	return s, scope, members
}

func healthy(s *Outbound, tag string, delay uint16) {
	s.history.StoreURLTestHistory(tag, &adapter.URLTestHistory{Time: time.Now(), Delay: delay})
}

func TestAutoSelectorBalancesRoutedFlows(t *testing.T) {
	s, _, members := testSelector(t, true)
	healthy(s, "a", 20)
	healthy(s, "b", 10)
	healthy(s, "c", 1)
	// The router resolves Selected before calling the terminal outbound. Neither
	// pre-match nor UI reads should reserve a turn, even across concurrent previews.
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, err := s.DialContext(ctx, "tcp", M.Socksaddr{}); !errors.Is(err, context.Canceled) {
		t.Fatalf("canceled dial: %v", err)
	}
	first, second := s.Selected("tcp"), s.Selected("tcp")
	if first.Tag() != "a" || second.Tag() != "a" || s.Selected("icmp") != nil {
		t.Fatal("inspection rotated or accepted an unsupported network")
	}
	if _, group := first.(adapter.OutboundGroup); group {
		t.Fatal("router would unwrap the balancing dialer")
	}
	for _, dialer := range []adapter.Outbound{first, second} {
		conn, err := dialer.DialContext(t.Context(), "tcp", M.Socksaddr{})
		if err != nil {
			t.Fatal(err)
		}
		conn.Close()
	}
	packet, err := s.Selected("udp").ListenPacket(t.Context(), M.Socksaddr{})
	if err != nil {
		t.Fatal(err)
	}
	packet.Close()
	if s.Selected("tcp").Tag() != "a" || s.Selected("udp").Tag() != "b" {
		t.Fatal("TCP and UDP rotations interfered")
	}
	conn, err := s.DialContext(t.Context(), "udp", M.Socksaddr{})
	if err != nil {
		t.Fatal(err)
	}
	conn.Close()
	if members["a"].calls.Load() != 2 || members["b"].calls.Load() != 2 || members["c"].calls.Load() != 0 {
		t.Fatalf("calls a=%d b=%d c=%d", members["a"].calls.Load(), members["b"].calls.Load(), members["c"].calls.Load())
	}
}

func TestAutoSelectorQueryStatsCountsActualMember(t *testing.T) {
	s, _, _ := testSelector(t, true)
	healthy(s, "a", 10)
	healthy(s, "b", 20)
	preview := s.Selected("tcp")
	first, err := s.DialContext(t.Context(), "tcp", M.Socksaddr{})
	if err != nil {
		t.Fatal(err)
	}
	first.Close()
	// The preview is still tagged a, but this flow goes to b.
	conn, err := preview.DialContext(t.Context(), "tcp", M.Socksaddr{Fqdn: "data.invalid"})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	if _, err := conn.Write([]byte("hi")); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadFull(conn, make([]byte, 5)); err != nil {
		t.Fatal(err)
	}
	packet, err := s.ListenPacket(t.Context(), M.Socksaddr{})
	if err != nil {
		t.Fatal(err)
	}
	defer packet.Close()
	if _, err := packet.WriteTo([]byte("ask"), &net.UDPAddr{IP: net.IPv4(192, 0, 2, 1), Port: 53}); err != nil {
		t.Fatal(err)
	}
	if _, _, err := packet.ReadFrom(make([]byte, 16)); err != nil {
		t.Fatal(err)
	}
	check := func(tag, direction string, want int64) {
		t.Helper()
		if got := s.QueryStats(tag, direction); got != want {
			t.Fatalf("%s %s: got %d bytes, want %d", tag, direction, got, want)
		}
	}
	check("b", "unknown", 0)
	check("unknown", "uplink", 0)
	check("b", "uplink", 2)
	check("b", "uplink", 0)
	check("b", "downlink", 5)
	check("a", "downlink", 8)
	check("a", "downlink", 0)
	check("a", "uplink", 3)
}

func TestAutoSelectorPrioritizesHealthPerNetwork(t *testing.T) {
	s, _, members := testSelector(t, false)
	members["a"].Adapter = outbound.NewAdapter("test", "a", []string{N.NetworkTCP}, nil)
	if s.Selected("udp").Tag() != "b" {
		t.Fatal("cold start chose a TCP-only member for UDP")
	}
	healthy(s, "a", 20)
	healthy(s, "b", 10)
	healthy(s, "c", 1)
	members["b"].err = context.Canceled
	_, err := s.DialContext(t.Context(), "tcp", M.Socksaddr{})
	if !errors.Is(err, context.Canceled) || s.Selected("tcp").Tag() != "b" {
		t.Fatal("cancellation changed health")
	}
	members["b"].err = errors.New("unreachable")
	_, err = s.Selected("tcp").DialContext(t.Context(), "tcp", M.Socksaddr{})
	if err != members["b"].err || members["a"].calls.Load() != 0 || members["c"].calls.Load() != 0 {
		t.Fatal("failed dial was replayed")
	}
	if s.Selected("tcp").Tag() != "b" || s.Selected("udp").Tag() != "b" {
		t.Fatal("one failed dial changed proxy health")
	}
	s.history.DeleteURLTestHistory("b")
	if s.Selected("tcp").Tag() != "a" || s.Selected("udp").Tag() != "c" {
		t.Fatal("failed probe should only leave compatible members")
	}
	s.history.DeleteURLTestHistory("a")
	if s.Selected("tcp").Tag() != "c" {
		t.Fatal("did not fail over to the next healthy tier")
	}
	healthy(s, "b", 10)
	if s.Selected("tcp").Tag() != "b" {
		t.Fatal("did not return to the recovered tier")
	}
}

func TestAutoSelectorUDPFailurePrefersBackupWithoutDroppingTCP(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s, _, members := testSelector(t, false)
		s.checked = true
		healthy(s, "a", 10)
		healthy(s, "c", 1)
		members["a"].err = errors.New("UDP association rejected")
		if _, err := s.ListenPacket(t.Context(), M.Socksaddr{}); err != members["a"].err || members["c"].calls.Load() != 0 {
			t.Fatal("failed UDP association was replayed")
		}
		members["a"].err = nil
		healthy(s, "a", 10)
		if len(s.recheck) != 0 || s.Selected("tcp").Tag() != "a" || s.Selected("udp").Tag() != "c" {
			t.Fatal("TCP health and UDP availability must be independent")
		}
		packet, err := s.ListenPacket(t.Context(), M.Socksaddr{})
		if err != nil || members["c"].calls.Load() != 1 {
			t.Fatal("new UDP flow did not use the backup")
		}
		packet.Close()
		s.history.DeleteURLTestHistory("c")
		if s.Selected("udp").Tag() != "a" {
			t.Fatal("one UDP refusal disabled the only healthy member")
		}
		healthy(s, "c", 1)
		time.Sleep(C.TCPTimeout)
		if s.Selected("udp").Tag() != "a" {
			t.Fatal("preferred UDP member did not recover")
		}
	})
}

func TestAutoSelectorConfirmsFailureWithoutReplayingTraffic(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s, scope, members := testSelector(t, false)
		members["b"].offline.Store(true)
		members["c"].offline.Store(true)
		if err := s.Start(adapter.StartStateStarted, scope); err != nil {
			t.Fatal(err)
		}
		synctest.Wait()
		for range 2 {
			if _, err := s.DialContext(t.Context(), "tcp", M.Socksaddr{Fqdn: "refused.invalid"}); err == nil {
				t.Fatal("expected destination refusal")
			}
			synctest.Wait()
		}
		if members["a"].calls.Load() != 4 || members["b"].calls.Load() != 1 || members["c"].calls.Load() != 1 {
			t.Fatal("expected two dials and just one extra probe of the selected member")
		}
		conn, err := s.DialContext(t.Context(), "tcp", M.Socksaddr{Fqdn: "data.invalid"})
		if err != nil {
			t.Fatalf("destination refusal disabled the only healthy proxy: %v", err)
		}
		conn.Close()
		time.Sleep(C.TCPTimeout)
		members["a"].offline.Store(true)
		if _, err := s.DialContext(t.Context(), "tcp", M.Socksaddr{}); err == nil {
			t.Fatal("expected proxy failure")
		}
		synctest.Wait()
		if s.Selected("tcp") != nil {
			t.Fatal("failed health probe did not retire the proxy")
		}
	})
}

func TestAutoSelectorProbesRecoverFromOutageAndPause(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s, scope, members := testSelector(t, true)
		for _, member := range members {
			member.offline.Store(true)
		}
		if err := s.Start(adapter.StartStateStarted, scope); err != nil {
			t.Fatal(err)
		}
		synctest.Wait()
		if s.Selected("tcp") != nil {
			t.Fatal("selected an unhealthy member after all probes failed")
		}
		members["c"].offline.Store(false)
		time.Sleep(3 * time.Minute)
		synctest.Wait()
		preview := s.Selected("tcp")
		if preview == nil || preview.Tag() != "c" {
			t.Fatal("failed group stopped checking its members")
		}
		if s.QueryStats("c", "uplink") != 0 {
			t.Fatal("health probe counted as user traffic")
		}
		s.pause.DevicePause()
		s.pause.NetworkPause()
		members["a"].offline.Store(false)
		s.InterfaceUpdated(t.Context())
		s.pause.NetworkWake()
		time.Sleep(4 * time.Minute)
		synctest.Wait()
		if members["a"].calls.Load() != 2 {
			t.Fatal("probed while the device was paused")
		}
		s.pause.DeviceWake()
		synctest.Wait()
		if s.Selected("tcp").Tag() != "a" {
			t.Fatal("wake did not recheck the preferred tier")
		}
		result := make(chan error, 1)
		go func() {
			_, err := s.DialContext(t.Context(), "tcp", M.Socksaddr{Fqdn: "blocked.invalid"})
			result <- err
		}()
		synctest.Wait()
		scope.Close()
		if err := <-result; !errors.Is(err, context.Canceled) {
			t.Fatalf("in-flight dial survived shutdown: %v", err)
		}
		if _, err := preview.DialContext(t.Context(), "tcp", M.Socksaddr{}); err == nil || s.Selected("tcp") != nil {
			t.Fatal("closed group remained usable")
		}
	})
}

func TestAutoSelectorRejectsInvalidMembership(t *testing.T) {
	for _, options := range []Options{
		{},
		{Outbounds: []string{"proxy"}},
		{Outbounds: []string{"a", "a"}},
		{Outbounds: []string{"a"}, Interval: -1},
		{Outbounds: []string{"a"}, Tiers: [][]string{{}}},
		{Outbounds: []string{"a"}, Tiers: [][]string{{"unknown"}}},
		{Outbounds: []string{"a"}, Tiers: [][]string{{"a"}, {"a"}}},
		{Outbounds: []string{"a", "b"}, Tiers: [][]string{{"a"}}},
	} {
		if _, err := NewOutbound(t.Context(), nil, nil, "proxy", options); err == nil {
			t.Errorf("accepted %+v", options)
		}
	}
}
