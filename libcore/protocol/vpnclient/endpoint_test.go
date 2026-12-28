package vpnclient_test

import (
	"context"
	"errors"
	"net/netip"
	"slices"
	"strings"
	"syscall"
	"testing"
	"time"

	"libcore/protocol/ikev2"
	"libcore/protocol/sstp"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/endpoint"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	tun "github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common/control"
	"github.com/sagernet/sing/common/json"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

type protectedNetwork struct{ adapter.NetworkManager }

func (protectedNetwork) InterfaceFinder() control.InterfaceFinder { return nil }
func (protectedNetwork) DefaultOptions() adapter.NetworkOptions   { return adapter.NetworkOptions{} }
func (protectedNetwork) AutoRedirectOutputMarkFunc() control.Func { return nil }
func (protectedNetwork) AutoDetectInterface() bool                { return true }
func (protectedNetwork) ProtectFunc() control.Func {
	return func(string, string, syscall.RawConn) error { return errors.New("test prohibits sockets") }
}
func (n protectedNetwork) AutoDetectInterfaceFunc() control.Func { return n.ProtectFunc() }

type transport struct{ adapter.DNSTransport }
type transports struct{ adapter.DNSTransportManager }

func (transports) Transport(tag string) (adapter.DNSTransport, bool) {
	return transport{}, tag == "bootstrap"
}

type offlineDNS struct {
	adapter.DNSRouter
	bootstrap chan string
}

var errOffline = errors.New("offline DNS")

func (d offlineDNS) Lookup(_ context.Context, domain string, options adapter.DNSQueryOptions) ([]netip.Addr, error) {
	if _, ok := options.Transport.(transport); ok {
		select {
		case d.bootstrap <- domain:
		default:
		}
	}
	return nil, errOffline
}

func createEndpoint(ctx context.Context, config string) (adapter.Endpoint, error) {
	registry := endpoint.NewRegistry()
	ikev2.RegisterEndpoint(registry)
	sstp.RegisterEndpoint(registry)
	ctx = service.ContextWith[option.EndpointOptionsRegistry](ctx, registry)
	var opt option.Endpoint
	if err := json.UnmarshalContext(ctx, []byte(config), &opt); err != nil {
		return nil, err
	}
	return registry.Create(ctx, nil, log.NewNOPFactory().Logger(), opt.Tag, opt.Type, opt.Options)
}

const (
	ikeConfig  = `{"type":"ikev2-client","tag":"vpn","server":"vpn.example","domain_resolver":"bootstrap","username":"user","password":"secret","transport":"udp","remote_id":"vpn.example"}`
	sstpConfig = `{"type":"sstp-client","tag":"vpn","server":"vpn.example","domain_resolver":"bootstrap","username":"user","password":"secret","tls":{"enabled":true,"server_name":"vpn.example"}}`
)

func TestEndpointValidation(t *testing.T) {
	ctx := service.ContextWith[adapter.DNSRouter](t.Context(), offlineDNS{})
	ctx = service.ContextWith[adapter.DNSTransportManager](ctx, transports{})
	for _, config := range []string{ikeConfig, sstpConfig} {
		if _, err := createEndpoint(ctx, config); err == nil {
			t.Fatal("accepted missing socket protection")
		}
	}
	ctx = service.ContextWith[adapter.NetworkManager](ctx, protectedNetwork{})
	for _, config := range []string{ikeConfig, sstpConfig} {
		if _, err := createEndpoint(ctx, config); err != nil {
			t.Fatal(err)
		}
		for _, field := range []string{`"system":true`, `"detour":"direct"`, `"bind_interface":"eth0"`, `"mtu":1`} {
			if _, err := createEndpoint(ctx, config[:len(config)-1]+","+field+"}"); err == nil {
				t.Errorf("accepted %s", field)
			}
		}
		for _, value := range []string{"user", "secret", "bootstrap"} {
			if _, err := createEndpoint(ctx, strings.Replace(config, `"`+value+`"`, `""`, 1)); err == nil {
				t.Errorf("accepted empty %s", value)
			}
		}
	}
	for _, config := range []string{
		strings.Replace(ikeConfig, `"udp"`, `"raw"`, 1),
		strings.Replace(ikeConfig, `"transport":"udp"`, `"certificate":"bad PEM"`, 1),
		strings.Replace(sstpConfig, `"enabled":true`, `"enabled":false`, 1),
		strings.Replace(sstpConfig, `"enabled":true`, `"enabled":true,"insecure":true`, 1),
		strings.Replace(sstpConfig, `"enabled":true`, `"enabled":true,"certificate":"bad PEM"`, 1),
		strings.Replace(sstpConfig, `"server_name":"vpn.example"`, `"server_name":"vpn.example\r\nX: bad"`, 1),
	} {
		if _, err := createEndpoint(ctx, config); err == nil {
			t.Error("accepted invalid protocol or certificate settings")
		}
	}
}

func TestEndpointUsesSingBoxDNSAndStopsOffline(t *testing.T) {
	for _, config := range []string{ikeConfig, sstpConfig} {
		dns := offlineDNS{bootstrap: make(chan string, 1)}
		ctx := service.ContextWith[adapter.DNSRouter](t.Context(), dns)
		ctx = service.ContextWith[adapter.DNSTransportManager](ctx, transports{})
		ctx = service.ContextWith[adapter.NetworkManager](ctx, protectedNetwork{})
		ep, err := createEndpoint(ctx, config)
		if err != nil {
			t.Fatal(err)
		}
		if _, inbound := ep.(tun.Handler); inbound || !slices.Equal(ep.Network(), []string{N.NetworkTCP, N.NetworkUDP}) {
			t.Fatal("expected an outbound-only TCP/UDP endpoint")
		}
		scope := adapter.NewScope(ctx, log.NewNOPFactory().Logger())
		t.Cleanup(func() { scope.Close() })
		err = ep.Start(adapter.StartStateInitialize, scope)
		if !tun.WithGVisor {
			if err == nil {
				t.Fatal("accepted missing userspace stack")
			}
			continue
		}
		if err != nil {
			t.Fatal(err)
		}
		if err := ep.Start(adapter.StartStatePostStart, scope); err != nil {
			t.Fatal(err)
		}
		select {
		case domain := <-dns.bootstrap:
			if domain != "vpn.example" {
				t.Fatal(domain)
			}
		case <-time.After(3 * time.Second):
			t.Fatalf("%s did not use configured DNS", ep.Type())
		}
		to := M.ParseSocksaddrHostPort("destination.example", 443)
		if _, err := ep.DialContext(ctx, N.NetworkTCP, to); !errors.Is(err, errOffline) {
			t.Fatalf("unexpected TCP resolution result: %v", err)
		}
		if _, err := ep.ListenPacket(ctx, to); !errors.Is(err, errOffline) {
			t.Fatalf("unexpected UDP resolution result: %v", err)
		}
		if err := scope.Close(); err != nil {
			t.Fatal(err)
		}
		if _, err := ep.ListenPacket(ctx, M.ParseSocksaddr("192.0.2.1:53")); err == nil {
			t.Fatal("opened packet connection after shutdown")
		}
	}
}
