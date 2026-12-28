package xray

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"errors"
	"io"
	"net"
	"os"
	"strings"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	singtrojan "github.com/sagernet/sing-box/protocol/trojan"
	singvless "github.com/sagernet/sing-box/protocol/vless"
	singvmess "github.com/sagernet/sing-box/protocol/vmess"
	"github.com/sagernet/sing/common/json"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"

	"github.com/xtls/xray-core/app/policy"
	inbound "github.com/xtls/xray-core/app/proxyman/inbound"
	"github.com/xtls/xray-core/common"
	"github.com/xtls/xray-core/common/buf"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/pipe"
	"github.com/xtls/xray-core/common/protocol"
	"github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/common/uuid"
	"github.com/xtls/xray-core/core/runtime"
	"github.com/xtls/xray-core/infra/conf"
	"github.com/xtls/xray-core/proxy"
	"github.com/xtls/xray-core/proxy/trojan"
	"github.com/xtls/xray-core/proxy/vless"
	vlessin "github.com/xtls/xray-core/proxy/vless/inbound"
	"github.com/xtls/xray-core/proxy/vmess"
	vmessin "github.com/xtls/xray-core/proxy/vmess/inbound"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/grpc"
	"github.com/xtls/xray-core/transport/internet/raw"
	"github.com/xtls/xray-core/transport/internet/splithttp"
	"github.com/xtls/xray-core/transport/internet/stat"
)

// Stop at Xray's dispatcher: the peer can echo decoded traffic but never dial a target.
type peerEcho struct{}

func peerDestination(dest xnet.Destination) bool {
	return dest == xnet.TCPDestination(xnet.LocalHostIP, 7) || dest == xnet.UDPDestination(xnet.LocalHostIP, 9)
}

func (peerEcho) Dispatch(ctx context.Context, dest xnet.Destination) (*buf.Link, error) {
	if !peerDestination(dest) {
		return nil, errors.New("unexpected Trojan destination")
	}
	r, w := pipe.New(pipe.WithSizeLimit(64 << 10))
	context.AfterFunc(ctx, r.Interrupt)
	return &buf.Link{Reader: r, Writer: w}, nil
}

func (peerEcho) DispatchLink(_ context.Context, dest xnet.Destination, link *buf.Link) error {
	if !peerDestination(dest) {
		return errors.New("unexpected VLESS/VMess destination")
	}
	defer common.Close(link.Writer)
	return buf.Copy(link.Reader, link.Writer)
}

type xrayPeer struct {
	profile                   map[string]any
	accepted                  atomic.Int32
	firstRead, received, sent atomic.Int64
	result                    atomic.Value
}

// Never include protocol errors verbatim: they can contain credentials or request data.
func peerError(err error) string {
	switch {
	case err == nil:
		return "ok"
	case errors.Is(err, io.EOF):
		return "EOF"
	case errors.Is(err, context.Canceled):
		return "canceled"
	case errors.Is(err, context.DeadlineExceeded), errors.Is(err, os.ErrDeadlineExceeded):
		return "timeout"
	case errors.Is(err, net.ErrClosed), errors.Is(err, io.ErrClosedPipe):
		return "closed"
	}
	for _, stage := range []string{"invalid protocol or invalid user", "failed to read first request", "failed to parse request", "failed to transfer request", "failed to write response"} {
		if strings.Contains(err.Error(), stage) {
			return stage
		}
	}
	return "other"
}

type observedTrojan struct {
	net.Conn
	peer *xrayPeer
}

func (c observedTrojan) Read(b []byte) (int, error) {
	n, err := c.Conn.Read(b)
	c.peer.firstRead.CompareAndSwap(-1, int64(n))
	c.peer.received.Add(int64(n))
	return n, err
}

func (c observedTrojan) Write(b []byte) (int, error) {
	n, err := c.Conn.Write(b)
	c.peer.sent.Add(int64(n))
	return n, err
}

func peerCheck(t testing.TB, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func startXrayPeer(t testing.TB, kind, network string, encrypted bool) *xrayPeer {
	t.Helper()
	userID := uuid.New()
	id := userID.String()
	p := &xrayPeer{profile: map[string]any{"server": "127.0.0.1", "tag": "peer"}}
	stream := &internet.MemoryStreamConfig{ProtocolName: "raw", ProtocolSettings: new(raw.Config)}
	listen := raw.ListenTCP
	network, mode, _ := strings.Cut(network, "/")
	switch network {
	case "grpc", "grpc-multi":
		stream.ProtocolName = "grpc"
		service, method := "echo", "echo"
		if network == "grpc-multi" {
			service, method = "/echo/Single|Multiple", "/echo/Multiple"
		}
		stream.ProtocolSettings = &grpc.Config{ServiceName: service}
		listen = grpc.Listen
		p.profile["xray_stream"] = map[string]any{"network": "grpc", "grpcSettings": map[string]any{
			"serviceName": method, "multiMode": network == "grpc-multi", "authority": "cdn.example",
		}}
	case "xhttp":
		if mode == "" {
			mode = "packet-up"
		}
		settings, err := (&conf.SplitHTTPConfig{Path: "/echo", Mode: mode}).Build()
		peerCheck(t, err)
		stream.ProtocolName, stream.ProtocolSettings = network, settings
		listen = splithttp.ListenXH
		p.profile["xray_stream"] = map[string]any{"network": network, "xhttpSettings": map[string]string{"path": "/echo", "mode": mode}}
	}
	ctx := runtime.ContextWithInstance(t.Context(), &runtime.Instance{Policy: new(policy.Instance)})
	ctx = inbound.ContextWithHandler(ctx, &inbound.AlwaysOnInboundHandler{StreamSettings: stream})
	var server proxy.Inbound
	var err error
	switch kind {
	case "vless":
		p.profile["uuid"] = id
		config := &vlessin.Config{Users: []*protocol.User{{Account: serial.ToTypedMessage(&vless.Account{Id: id})}}, Decryption: "none"}
		if encrypted {
			key, err := ecdh.X25519().GenerateKey(rand.Reader)
			peerCheck(t, err)
			config.Decryption = base64.RawURLEncoding.EncodeToString(key.Bytes())
			p.profile["encryption"] = "mlkem768x25519plus.native.1rtt." + base64.RawURLEncoding.EncodeToString(key.PublicKey().Bytes())
		}
		server, err = vlessin.New(ctx, config)
	case "vmess":
		p.profile["uuid"], p.profile["security"] = id, "aes-128-gcm"
		server, err = vmessin.New(ctx, &vmessin.Config{User: []*protocol.User{{Account: serial.ToTypedMessage(&vmess.Account{Id: id})}}})
	case "trojan":
		p.firstRead.Store(-1)
		p.profile["password"] = id
		server, err = trojan.NewServer(ctx, &trojan.ServerConfig{Users: []*protocol.User{{Account: serial.ToTypedMessage(&trojan.Account{Password: id})}}})
	default:
		t.Fatal("unknown peer protocol")
	}
	peerCheck(t, err)
	t.Cleanup(func() { common.Close(server) })
	handle := func(ctx context.Context, conn stat.Connection) {
		p.accepted.Add(1)
		if kind == "trojan" && network == "xhttp" {
			conn = observedTrojan{conn, p}
		}
		go func() {
			stop := context.AfterFunc(ctx, func() { conn.Close() })
			ctx := session.ContextWithInbound(ctx, &session.Inbound{Conn: conn})
			err := server.Process(ctx, xnet.Network_TCP, conn, peerEcho{})
			p.result.Store(peerError(err))
			if stop() {
				conn.Close()
			}
		}()
	}
	p.profile["server_port"] = listenXrayPeerTCP(t, ctx, listen, stream, handle)
	return p
}

func listenXrayPeerTCP(t testing.TB, ctx context.Context, listen internet.ListenFunc, stream *internet.MemoryStreamConfig, handle internet.ConnHandler) uint16 {
	t.Helper()
	// Xray treats port zero as a Unix socket. Retry if the ephemeral port was reclaimed.
	var listener internet.Listener
	var err error
	for range 3 {
		reserved, errReserve := net.Listen("tcp4", "127.0.0.1:0")
		peerCheck(t, errReserve)
		port := M.SocksaddrFromNet(reserved.Addr()).Port
		peerCheck(t, reserved.Close())
		listener, err = listen(ctx, xnet.LocalHostIP, xnet.Port(port), stream, handle)
		if !errors.Is(err, syscall.EADDRINUSE) {
			break
		}
	}
	peerCheck(t, err)
	t.Cleanup(func() { listener.Close() })
	return M.SocksaddrFromNet(listener.Addr()).Port
}

func (p *xrayPeer) outbound(t testing.TB, kind string) adapter.Outbound {
	t.Helper()
	registry := outbound.NewRegistry()
	RegisterOutbound(registry)
	singvless.RegisterOutbound(registry)
	singvmess.RegisterOutbound(registry)
	singtrojan.RegisterOutbound(registry)
	ctx := service.ContextWith[option.OutboundOptionsRegistry](t.Context(), registry)
	p.profile["type"] = kind
	data, err := json.Marshal(p.profile)
	peerCheck(t, err)
	var profile option.Outbound
	peerCheck(t, json.UnmarshalContext(ctx, data, &profile))
	logger := log.NewNOPFactory().Logger()
	client, err := registry.CreateOutbound(ctx, nil, logger, profile.Tag, profile.Type, profile.Options)
	peerCheck(t, err)
	scope := adapter.NewScope(ctx, logger)
	t.Cleanup(func() {
		if err := scope.Close(); err != nil {
			t.Error(err)
		}
	})
	for _, stage := range adapter.ListStartStages {
		peerCheck(t, scope.Start(profile.Tag, client.(adapter.Lifecycle), stage))
	}
	return client
}

func TestXrayPeer(t *testing.T) {
	for _, tc := range []struct {
		name, kind, network string
		encrypted, mux      bool
	}{
		{name: "VLESS/encryption", kind: "vless", encrypted: true},
		{name: "VLESS/encryption-mux", kind: "vless", encrypted: true, mux: true},
		{name: "VLESS/grpc", kind: "vless", network: "grpc"},
		{name: "VLESS/grpc-multi", kind: "vless", network: "grpc-multi"},
		{name: "VLESS/xhttp", kind: "vless", network: "xhttp"},
		{name: "VMess/mux", kind: "vmess", mux: true},
		{name: "Trojan", kind: "trojan"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			p := startXrayPeer(t, tc.kind, tc.network, tc.encrypted)
			if tc.mux {
				p.profile["xray_multiplex"] = map[string]int{"maxInnerConns": 4, "xudpMaxInnerConns": 4}
			}
			client := p.outbound(t, "xray-"+tc.kind)
			ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
			defer cancel()
			deadline, _ := ctx.Deadline()
			for index, network := range []string{"tcp", "udp"} {
				dest := M.ParseSocksaddr("127.0.0.1:7")
				if network == "udp" {
					dest.Port = 9
				}
				// Keep both children open. Each native pool should use just one carrier.
				for i := range 2 {
					conn, err := client.DialContext(ctx, network, dest)
					peerCheck(t, err)
					defer conn.Close()
					peerCheck(t, conn.SetDeadline(deadline))
					for _, payload := range [][]byte{{byte(i)}, bytes.Repeat([]byte{0xff, 0, byte(i)}, 400)} {
						_, err := conn.Write(payload)
						peerCheck(t, err)
						var reply [2048]byte
						var n int
						if network == "udp" {
							n, err = conn.Read(reply[:])
						} else {
							n, err = io.ReadFull(conn, reply[:len(payload)])
						}
						peerCheck(t, err)
						if !bytes.Equal(reply[:n], payload) {
							t.Fatalf("%s echo mismatch: got %d bytes, want %d", network, n, len(payload))
						}
					}
				}
				if n := p.accepted.Load(); tc.mux && n != int32(index+1) {
					t.Fatalf("got %d carriers after %s sessions, want one per pool", n, network)
				}
			}
		})
	}
}

// One payload per round trip. Allocation counts include the shared in-process peer.
func BenchmarkXrayPeer(b *testing.B) {
	for _, kind := range []string{"vless", "vmess", "trojan"} {
		b.Run(kind, func(b *testing.B) {
			p := startXrayPeer(b, kind, "", false)
			for _, prefix := range []string{"", "xray-"} {
				b.Run(prefix+kind, func(b *testing.B) {
					client := p.outbound(b, prefix+kind)
					conn, err := client.DialContext(b.Context(), "tcp", M.ParseSocksaddr("127.0.0.1:7"))
					peerCheck(b, err)
					defer conn.Close()
					peerCheck(b, conn.SetDeadline(time.Now().Add(time.Minute)))
					payload := bytes.Repeat([]byte{0x5a}, 32<<10)
					reply := make([]byte, len(payload))
					roundTrip := func() {
						if _, err := conn.Write(payload); err != nil {
							b.Fatal(err)
						}
						if _, err := io.ReadFull(conn, reply); err != nil {
							b.Fatal(err)
						}
					}
					roundTrip()
					if !bytes.Equal(payload, reply) {
						b.Fatal("invalid echo")
					}
					b.ReportAllocs()
					b.SetBytes(int64(len(payload)))
					for b.Loop() {
						roundTrip()
					}
				})
			}
		})
	}
}
