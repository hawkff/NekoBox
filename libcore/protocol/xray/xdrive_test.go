package xray

import (
	"context"
	"encoding/pem"
	"errors"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/json"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"

	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/infra/conf"
	"github.com/xtls/xray-core/transport/internet"
	xtls "github.com/xtls/xray-core/transport/internet/tls"
)

const xdriveJSON = `{"type":"xray-xdrive","tag":"drive","server":"127.0.0.1","server_port":443,
	"uuid":"private-id","encryption":"mlkem768x25519plus.native.0rtt.AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8",
	"xdrive":{"service":"google-drive","remoteFolder":"folder","secrets":["test-client","test-secret","test-refresh"]}}`

func TestXDriveRegistration(t *testing.T) {
	registry := outbound.NewRegistry()
	RegisterXDrive(registry)
	ctx := service.ContextWith[option.OutboundOptionsRegistry](t.Context(), registry)
	var profile option.Outbound
	if err := json.UnmarshalContext(ctx, []byte(xdriveJSON), &profile); err != nil {
		t.Fatal(err)
	}
	logger := log.NewNOPFactory().Logger()
	client, err := registry.CreateOutbound(ctx, nil, logger, profile.Tag, profile.Type, profile.Options)
	if err != nil {
		t.Fatal(err)
	}
	scope := adapter.NewScope(ctx, logger)
	defer scope.Close()
	if err := scope.Start(profile.Tag, client.(adapter.Lifecycle), adapter.StartStateInitialize); err != nil {
		t.Fatal(err)
	}
	for _, field := range []string{`"flow":"xtls-rprx-vision"`, `"tls":{"insecure":true}`, `"testpre":1`, `"multiplex":{"enabled":true}`} {
		var invalid option.Outbound
		if err := json.UnmarshalContext(ctx, []byte("{"+field+","+xdriveJSON[1:]), &invalid); err == nil {
			t.Errorf("accepted %s", field)
		}
	}
}

func TestXDriveValidation(t *testing.T) {
	var valid xdriveOptions
	if err := json.Unmarshal([]byte(xdriveJSON), &valid); err != nil {
		t.Fatal(err)
	}
	v, drive, err := valid.build()
	if err != nil || v.Multiplex.GetMaxInnerConns() != 128 || drive.Service != "google-drive" {
		t.Fatalf("expected native XDRIVE multiplex: %v", err)
	}
	for name, mutate := range map[string]func(*xdriveOptions){
		"missing ID":         func(o *xdriveOptions) { o.UUID = "" },
		"invalid ID":         func(o *xdriveOptions) { o.UUID = strings.Repeat("private-id", 4) },
		"missing server":     func(o *xdriveOptions) { o.Server = "" },
		"no encryption":      func(o *xdriveOptions) { o.Encryption = "none" },
		"invalid encryption": func(o *xdriveOptions) { o.Encryption = "test-secret" },
		"no mux":             func(o *xdriveOptions) { o.Multiplex = &conf.MultiplexConfig{} },
		"mux bypass":         func(o *xdriveOptions) { o.Multiplex = &conf.MultiplexConfig{MaxInnerConns: 8, XudpProxyUDP443: "skip"} },
		"missing folder":     func(o *xdriveOptions) { o.XDrive.RemoteFolder = "" },
		"invalid folder ID":  func(o *xdriveOptions) { o.XDrive.RemoteFolder = "../" },
		"missing credential": func(o *xdriveOptions) { o.XDrive.Secrets = []string{"test-client", "test-secret", ""} },
		"local":              func(o *xdriveOptions) { o.XDrive.Service = "local" },
		"template":           func(o *xdriveOptions) { o.XDrive.Service = "template" },
		"HTTP": func(o *xdriveOptions) {
			o.XDrive.Service = "s3"
			o.XDrive.S3 = &conf.XDriveS3Config{Endpoint: "http://127.0.0.1", Bucket: "bucket"}
		},
		"excessive lanes": func(o *xdriveOptions) { o.XDrive.Xmux.MaxConnections.To = 1 << 30 },
	} {
		o := valid
		mutate(&o)
		if _, _, err := o.build(); err == nil || strings.Contains(err.Error(), "test-secret") || strings.Contains(err.Error(), "private-id") {
			t.Errorf("%s: expected sanitized validation failure", name)
		}
	}
}

type blockedXDriveDialer struct {
	N.Dialer
	called atomic.Bool
}

func (d *blockedXDriveDialer) DialContext(context.Context, string, M.Socksaddr) (net.Conn, error) {
	d.called.Store(true)
	return nil, errors.New("test-secret")
}

func TestXDriveProtectedS3(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	var announced atomic.Bool
	server := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodPut && strings.HasPrefix(r.URL.Path, "/bucket/folder/sessions/") && r.Header.Get("Authorization") != "" {
			announced.Store(true)
			return
		}
		w.Write([]byte(`<ListBucketResult/>`))
	}))
	server.EnableHTTP2 = true
	server.StartTLS()
	defer server.Close()
	var o xdriveOptions
	if err := json.Unmarshal([]byte(xdriveJSON), &o); err != nil {
		t.Fatal(err)
	}
	o.ServerPort = M.SocksaddrFromNet(server.Listener.Addr()).Port
	o.XDrive.Service = "s3"
	o.XDrive.S3 = &conf.XDriveS3Config{Endpoint: server.URL, Bucket: "bucket"}
	_, config, err := o.build()
	if err != nil {
		t.Fatal(err)
	}
	d, err := dialer.New(ctx, o.DialerOptions, false)
	if err != nil {
		t.Fatal(err)
	}
	dest := xnet.TCPDestination(xnet.ParseAddress(o.Server), xnet.Port(o.ServerPort))
	first := newXDriveTransport(ctx, config, o.Build(), d)
	defer first.Close()
	if conn, err := first.Dial(ctx, dest); err == nil {
		conn.Close()
		t.Fatal("accepted untrusted S3 certificate")
	}
	root := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: server.Certificate().Raw})
	first.settings.SecuritySettings = &xtls.Config{DisableSystemRoot: true, Certificate: []*xtls.Certificate{{Usage: xtls.Certificate_AUTHORITY_VERIFY, Certificate: root}}}
	conn, err := first.Dial(ctx, dest)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	if !announced.Load() {
		t.Fatal("missing signed XDRIVE session announcement")
	}
	// Identical storage, TLS and front; only the protected dialer differs.
	blocked := new(blockedXDriveDialer)
	second := newXDriveTransport(ctx, config, o.Build(), blocked)
	defer second.Close()
	second.settings.SecuritySettings = first.settings.SecuritySettings
	if conn, err := second.Dial(ctx, dest); err == nil {
		conn.Close()
		t.Fatal("reused a different profile's HTTP pool")
	} else if !blocked.called.Load() || strings.Contains(err.Error(), "test-secret") {
		t.Fatal("did not isolate the protected dialer or redact the error")
	}
	previous := first.settings.OwnerCtx
	first.InterfaceUpdated(ctx)
	if previous.Err() == nil || first.settings.OwnerCtx.Err() != nil {
		t.Fatal("network change did not rotate XDRIVE sessions")
	}
	second.Close()
	blocked.called.Store(false)
	for _, key := range []*internet.SocketConfig{nil, {}, second.settings.SocketSettings} {
		if conn, err := internet.DialSystem(ctx, dest, key); err == nil {
			conn.Close()
			t.Fatal("unbound socket dialed directly")
		}
	}
	if blocked.called.Load() {
		t.Fatal("closed dialer still reachable")
	}
}
