package xray

import (
	"strings"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/json"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
)

func TestXrayMultiplexRegistration(t *testing.T) {
	registry := outbound.NewRegistry()
	RegisterOutbound(registry)
	ctx := service.ContextWith[option.OutboundOptionsRegistry](t.Context(), registry)
	logger := log.NewNOPFactory().Logger()
	scope := adapter.NewScope(ctx, logger)
	defer scope.Close()
	build := func(kind, fields string) (*client, error) {
		var profile option.Outbound
		raw := `{"type":"xray-` + kind + `","server":"127.0.0.1","server_port":443,` + fields + `}`
		if err := json.UnmarshalContext(ctx, []byte(raw), &profile); err != nil {
			return nil, err
		}
		out, err := registry.CreateOutbound(ctx, nil, logger, profile.Tag, profile.Type, profile.Options)
		if err != nil {
			return nil, err
		}
		c := out.(*client)
		return c, scope.Start(kind, c, adapter.StartStateInitialize)
	}
	const id = `"uuid":"private-id",`
	const encryption = `"encryption":"mlkem768x25519plus.native.0rtt.AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8",`
	const vision = `"flow":"xtls-rprx-vision","tls":{"enabled":true,"server_name":"example.org"},`
	const pool = `"xray_multiplex":{"maxInnerConns":4,"maxReuseTimes":17,"xudpMaxInnerConns":2,"xudpMaxReuseTimes":9}`
	for _, kind := range []string{"vless", "vmess"} {
		c, err := build(kind, id+pool)
		if err != nil {
			t.Fatal(err)
		}
		if !c.MultiplexEnabled() || c.pool.config.MaxInnerConns != 4 || c.pool.config.MaxReuseTimes != 17 || c.pool.config.XudpMaxInnerConns != 2 || c.pool.config.XudpMaxReuseTimes != 9 {
			t.Fatalf("%s did not preserve the native pool settings", kind)
		}
		if conn, err := c.ListenPacket(ctx, M.ParseSocksaddr("127.0.0.1:443")); err == nil {
			conn.Close()
			t.Fatalf("%s accepted UDP/443 with the default reject policy", kind)
		}
	}
	c, err := build("vless", id+encryption+vision+`"xray_multiplex":{"xudpMaxInnerConns":2}`)
	if err != nil || c.MultiplexEnabled() || c.pool == nil {
		t.Fatalf("expected encrypted Vision with an XUDP-only pool: %v", err)
	}
	for i, tc := range []struct{ kind, fields string }{
		{"vless", id + `"encryption":"test-secret"`},
		{"vless", id + strings.Replace(encryption, "0rtt.", "0rtt.100-35-35.100-1-2001.", 1) + pool},
		{"vless", id + `"flow":"test-secret"`},
		{"vless", id + vision + pool},
		{"vless", id + `"multiplex":{"enabled":true},` + pool},
		{"vless", id + `"packet_encoding":"packetaddr",` + pool},
		{"vmess", id + `"security":"none",` + pool},
		{"vmess", id + `"xray_multiplex":{"maxInnerConns":-1}`},
		{"vmess", id + `"xray_multiplex":{"maxInnerConns":1,"xudpProxyUDP443":"test-secret"}`},
		{"vless", id + `"xray_multiplex":{"maxInnerConns":0,"xudpProxyUDP443":"reject"}`},
		{"vmess", id + `"xray_multiplex":{"enabled":true}`},
		{"vless", id + `"xray_multiplex":null`},
		{"trojan", `"password":"test-secret",` + pool},
		{"trojan", `"password":"test-secret","tls":{"enabled":true},"xray_stream":{"network":"raw"}`},
		{"vless", id + `"transport":{"type":"ws"},"xray_stream":{"network":"raw"}`},
	} {
		if _, err := build(tc.kind, tc.fields); err == nil || strings.Contains(err.Error(), "test-secret") || strings.Contains(err.Error(), "private-id") {
			t.Errorf("expected sanitized rejection for %s case %d", tc.kind, i)
		}
	}
}
