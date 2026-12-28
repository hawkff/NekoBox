package xray

import (
	"context"
	"net"
	"net/netip"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/json"
	"github.com/sagernet/sing/service"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/transport/internet"
)

type splitResolvers struct{ adapter.DNSTransportManager }
type splitResolver struct {
	adapter.DNSTransport
	name string
}

func (splitResolvers) Transport(tag string) (adapter.DNSTransport, bool) {
	return splitResolver{name: tag}, tag == "upload" || tag == "download"
}

type splitDNS struct {
	adapter.DNSRouter
	queries []string
}

func (r *splitDNS) Lookup(_ context.Context, domain string, opts adapter.DNSQueryOptions) ([]netip.Addr, error) {
	r.queries = append(r.queries, domain+" via "+opts.Transport.(splitResolver).name)
	return nil, net.ErrClosed
}

func TestSplitXHTTPResolverIsolation(t *testing.T) {
	registry := outbound.NewRegistry()
	RegisterOutbound(registry)
	router := new(splitDNS)
	ctx := service.ContextWith[option.OutboundOptionsRegistry](t.Context(), registry)
	ctx = service.ContextWith[adapter.DNSTransportManager](ctx, splitResolvers{})
	ctx = service.ContextWith[adapter.DNSRouter](ctx, router)
	const fields = `"server":"up.invalid","server_port":443,"domain_resolver":"upload","xray_download_resolver":"download"`
	for _, kind := range []string{"vless", "vmess", "trojan"} {
		account := `"uuid":"peer"`
		if kind == "trojan" {
			account = `"password":"peer"`
		}
		build := func(stream string) (adapter.Outbound, error) {
			var profile option.Outbound
			data := `{"type":"xray-` + kind + `",` + account + `,` + fields + stream + `}`
			if err := json.UnmarshalContext(ctx, []byte(data), &profile); err != nil {
				return nil, err
			}
			return registry.CreateOutbound(ctx, nil, log.NewNOPFactory().Logger(), kind, profile.Type, profile.Options)
		}
		for _, invalid := range []string{"", `,"xray_stream":{"network":"tcp"}`} {
			if _, err := build(invalid); err == nil {
				t.Fatal("accepted a download resolver without a separate endpoint")
			}
		}
		proxy, err := build(`,"xray_stream":` + nativeSplitSockets)
		if err != nil {
			t.Fatal(err)
		}
		tr := proxy.(*client).transport.(*nativeTransport)
		defer tr.Close()
		pool, err := tr.currentPool()
		if err != nil {
			t.Fatal(err)
		}
		router.queries = nil
		for _, leg := range []struct {
			key  *internet.SocketConfig
			dest xnet.Destination
		}{
			{pool.key, xnet.TCPDestination(xnet.DomainAddress("up.invalid"), 443)},
			{pool.downloadKey, xnet.UDPDestination(xnet.DomainAddress("download.invalid"), 8443)},
		} {
			if conn, err := internet.DialSystem(ctx, leg.dest, leg.key); err == nil {
				conn.Close()
				t.Fatal("dial escaped the failed resolver")
			}
		}
		if len(router.queries) != 2 || router.queries[0] != "up.invalid via upload" || router.queries[1] != "download.invalid via download" {
			t.Fatalf("%s: wrong resolver: %v", kind, router.queries)
		}
	}
}
