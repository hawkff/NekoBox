package libcore

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"os"
	"strings"
	"testing"

	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-tun"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
	"golang.org/x/sys/unix"
)

func TestVPNClientEndpointFields(t *testing.T) {
	registry := nekoboxAndroidEndpointRegistry()
	if _, ok := registry.CreateOptions("openvpn-server"); ok {
		t.Fatal("registered an OpenVPN server")
	}
	ctx := service.ContextWith[option.EndpointOptionsRegistry](context.Background(), registry)
	for protocol, fields := range map[string][]string{
		"openvpn-client": {
			`"mode":"static_key"`, `"static_key_path":"file"`, `"auth_user_pass":"file"`,
			`"tls":{"certificate_path":"file"}`, `"tls":{"crl_path":"file"}`,
			`"tls":{"control_wrap":{"key_path":"file"}}`, `"tls":{"remote_certificate_tls":"none"}`,
			`"tls":{"certificate_profile":"insecure"}`, `"data_ciphers":"NONE"`,
		},
		"openconnect": {
			`"csd":{"wrapper_path":"file"}`, `"hip":{"wrapper_path":"file"}`, `"tncc":{"wrapper_path":"file"}`,
			`"token":{"secret_path":"file"}`, `"tls":{"certificate_authority_path":"file"}`,
			`"tls":{"peer_fingerprint":"sha256:abcd"}`, `"allow_insecure_crypto":true`,
		},
	} {
		if _, ok := registry.CreateOptions(protocol); !ok {
			t.Fatalf("missing %s endpoint", protocol)
		}
		for _, field := range append(fields, `"system":true`, `"detour":"other"`, `"protect_path":"file"`,
			`"netns":"other"`, `"bind_interface":"other"`, `"tls":{"insecure":true}`,
			`"tls":{"client_certificate_path":"file"}`, `"tls":{"client_key_path":"file"}`) {
			var ep option.Endpoint
			if err := ep.UnmarshalJSONContext(ctx, []byte(`{"type":"`+protocol+`",`+field+`}`)); err == nil {
				t.Errorf("%s accepted %s", protocol, field)
			}
		}
	}
}

func TestVPNClientValidation(t *testing.T) {
	registry := nekoboxAndroidEndpointRegistry()
	ctx := service.ContextWith[option.EndpointOptionsRegistry](context.Background(), registry)
	for _, test := range []struct{ config, want string }{
		{`{"type":"openvpn-client","server":"vpn.invalid","server_port":1194,"tls":{}}`, "tls.certificate"},
		{`{"type":"openvpn-client","server":"vpn.invalid","server_port":1194,"auth":"NONE"}`, "auth digest"},
		{`{"type":"openconnect","server":"vpn.invalid"}`, "flavor"},
		{`{"type":"openconnect","server":"vpn.invalid","flavor":"anyconnect"}`, "flavor"},
		{`{"type":"openconnect","server":"vpn.invalid","flavor":"gp"}`, "flavor"},
		{`{"type":"openconnect","server":"vpn.invalid","flavor":"nc"}`, "flavor"},
		{`{"type":"openconnect","server":"vpn.invalid","flavor":"pulse"}`, "socket protection"},
		{`{"type":"openvpn-client","server":"vpn.invalid","server_port":1194,"tls":{"certificate":"inline"}}`, "socket protection"},
	} {
		var ep option.Endpoint
		if err := ep.UnmarshalJSONContext(ctx, []byte(test.config)); err != nil {
			t.Fatal(err)
		}
		if _, err := registry.Create(ctx, nil, nil, "vpn", ep.Type, ep.Options); err == nil || !strings.Contains(err.Error(), test.want) {
			t.Errorf("%s: expected %q, got %v", test.config, test.want, err)
		}
	}
}

func TestVPNClientRequiresAutoDetectInterface(t *testing.T) {
	instance, err := NewSingBoxInstance(`{"endpoints":[{"type":"openconnect","server":"vpn.invalid","flavor":"f5"}]}`, nil)
	if err == nil {
		instance.Close()
		t.Fatal("accepted an unprotected dialer")
	}
	if !strings.Contains(err.Error(), "route.auto_detect_interface") {
		t.Fatal(err)
	}
}

func TestOpenConnectRejectsHTTP(t *testing.T) {
	if !tun.WithGVisor {
		t.Skip("userspace VPN clients require with_gvisor")
	}
	instance, err := NewSingBoxInstance(`{
		"route":{"auto_detect_interface":true},
		"endpoints":[{"type":"openconnect","server":"http://vpn.invalid","flavor":"fortinet"}]
	}`, nil)
	if err == nil {
		instance.Close()
		t.Fatal("accepted a cleartext OpenConnect server")
	}
	if !strings.Contains(err.Error(), "HTTPS") {
		t.Fatal(err)
	}
}

func TestVPNClientsPreStart(t *testing.T) {
	if !tun.WithGVisor {
		t.Skip("userspace VPN clients require with_gvisor")
	}
	instance, err := NewSingBoxInstance(`{
		"log":{"disabled":true},
		"dns":{"servers":[{"type":"udp","tag":"resolver","server":"127.0.0.1"}]},
		"route":{"auto_detect_interface":true,"final":"vpn"},
		"endpoints":[
			{"type":"openvpn-client","tag":"vpn","server":"vpn.invalid","server_port":1194,"network":"udp",
			 "domain_resolver":"resolver","tls":{"peer_fingerprint":"`+strings.Repeat("a", 64)+`"}},
			{"type":"openconnect","tag":"oc","server":"https://vpn.invalid:443/group","flavor":"fortinet",
			 "domain_resolver":{"server":"resolver"},"username":"alice","password":"test"}
		]
	}`, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { instance.Close() })
	// The clients dial only at PostStart; PreStart initializes the stacks offline.
	if err := instance.PreStart(); err != nil {
		t.Fatal(err)
	}
	for _, tag := range []string{"vpn", "oc"} {
		options, ok := instance.dialOptions(tag)
		if !ok || options == nil {
			t.Fatalf("missing dialer options for %s", tag)
		}
		if resolver := options.TakeDialerOptions().DomainResolver; resolver == nil || resolver.Server != "resolver" {
			t.Fatalf("%s lost its domain resolver", tag)
		}
		ep, ok := instance.Endpoint().Get(tag)
		if !ok {
			t.Fatalf("missing endpoint %s", tag)
		}
		handler := ep.(tun.Handler)
		src, dst := netip.MustParseAddrPort("192.0.2.1:1234"), netip.MustParseAddrPort("127.0.0.1:80")
		if handler.JudgeFlow(unix.IPPROTO_TCP, src, dst, nil).Action != tun.ActionDrop {
			t.Fatalf("%s accepted an incoming flow", tag)
		}
		conn, peer := net.Pipe()
		var rejected error
		handler.NewConnectionEx(t.Context(), conn, M.SocksaddrFromNetIP(src), M.SocksaddrFromNetIP(dst), func(err error) { rejected = err })
		peer.Close()
		if !errors.Is(rejected, os.ErrPermission) {
			t.Fatalf("%s did not reject an incoming connection: %v", tag, rejected)
		}
	}
}
