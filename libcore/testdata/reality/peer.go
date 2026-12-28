// Loopback-only REALITY/Vision peer. Build from the libcore module with -tags with_utls.
package main

import (
	"bufio"
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"time"

	"github.com/sagernet/sing-box/common/tls"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-vmess/vless"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

// No proxy egress: only the authenticated VLESS stream can reach this HTTP response.
type answer struct {
	public, benchmark string
}

func (a answer) NewConnectionEx(_ context.Context, conn net.Conn, _, dst M.Socksaddr, _ N.CloseHandlerFunc) {
	if dst != M.ParseSocksaddr("127.0.0.1:9") {
		return
	}
	req, err := http.ReadRequest(bufio.NewReader(io.LimitReader(conn, 4096)))
	if err != nil || req.Method != http.MethodGet {
		return
	}
	var body string
	switch req.RequestURI {
	case "/vision":
		body = a.public
	case "/benchmark":
		body = a.benchmark
	default:
		return
	}
	fmt.Fprintf(conn, "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: %d\r\n\r\n%s", len(body), body)
}

func (answer) NewPacketConnectionEx(context.Context, N.PacketConn, M.Socksaddr, M.Socksaddr, N.CloseHandlerFunc) {
}

func main() {
	key, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		panic(err)
	}
	public := base64.RawURLEncoding.EncodeToString(key.PublicKey().Bytes())
	target := httptest.NewUnstartedServer(http.NotFoundHandler())
	target.Config.ErrorLog = log.New(io.Discard, "", 0)
	target.EnableHTTP2 = true
	target.StartTLS()
	defer target.Close()
	addr := M.SocksaddrFromNet(target.Listener.Addr())
	ctx := context.Background()
	server, err := tls.NewRealityServer(ctx, nil, option.InboundTLSOptions{
		Enabled: true, ServerName: "peer.test",
		Reality: &option.InboundRealityOptions{
			Enabled: true, ShortID: []string{"0123456789abcdef"},
			PrivateKey: base64.RawURLEncoding.EncodeToString(key.Bytes()),
			Handshake: option.InboundRealityHandshakeOptions{
				ServerOptions: option.ServerOptions{Server: addr.AddrString(), ServerPort: addr.Port},
			},
		},
	})
	if err != nil {
		panic(err)
	}
	if err := server.Start(); err != nil {
		panic(err)
	}
	defer server.Close()
	// FetchText reads up to 64 KiB. Bind the entire ASCII fixture to this run's peer.
	service := vless.NewService[int](logger.NOP(), answer{
		public: public, benchmark: public + strings.Repeat("x", (64<<10)-len(public)),
	})
	service.UpdateUsers([]int{0}, []string{"00000000-0000-4000-8000-000000000001"}, []string{vless.FlowVision})
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		panic(err)
	}
	defer listener.Close()
	time.AfterFunc(2*time.Minute, func() { listener.Close() })
	fmt.Println(listener.Addr().(*net.TCPAddr).Port, public)
	for {
		conn, err := listener.Accept()
		if err != nil {
			return
		}
		go func() {
			defer conn.Close()
			conn.SetDeadline(time.Now().Add(12 * time.Second))
			secured, err := tls.ServerHandshake(ctx, conn, server)
			if err == nil {
				defer secured.Close()
				service.NewConnection(ctx, secured, M.SocksaddrFromNet(conn.RemoteAddr()), nil)
			}
		}()
	}
}
