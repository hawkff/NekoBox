package main

import (
	"bufio"
	"context"
	"io"
	"net"
	"net/http"
	"time"
)

var statusPingTimeout = 10 * time.Second

const maxStatusHeader = 8 << 10

// serveStatus answers http://status.tailcat/: for each request, once its headers arrived, one fresh discovery
// ping, then 204 with the path it took. A failed ping closes the connection without any response, so the
// caller's test fails within its own budget instead of reading a late error page. Only a bodyless GET or HEAD is
// answered, as libcore's URL test sends; anything else, an Expect header included, closes the connection
// without reading on. Headers are bounded in size and time.
func (s *sidecar) serveStatus(conn net.Conn) {
	headerLimit := s.limit().statusHeader // for each request's headers, and for writing the answer
	limited := &io.LimitedReader{R: conn}
	reader := bufio.NewReader(limited)
	for {
		limited.N = maxStatusHeader
		conn.SetReadDeadline(time.Now().Add(headerLimit))
		request, err := http.ReadRequest(reader)
		if err != nil || !bodylessProbe(request) {
			return
		}
		if s.tunnel == nil {
			return
		}
		ctx, cancel := context.WithTimeout(context.Background(), statusPingTimeout)
		result, err := s.tunnel.DiscoPing(ctx)
		cancel()
		if err != nil {
			return
		}
		response := "HTTP/1.1 204 No Content\r\nX-Tailcat-Path: direct\r\n"
		if result.Endpoint == "" {
			response = "HTTP/1.1 204 No Content\r\nX-Tailcat-Path: relay\r\n"
			if relay := relayLabel(result.DERPRegionCode); relay != "" {
				response += "X-Tailcat-Relay: " + relay + "\r\n"
			}
		}
		if request.Close {
			response += "Connection: close\r\n"
		}
		conn.SetWriteDeadline(time.Now().Add(headerLimit))
		if _, err := io.WriteString(conn, response+"\r\n"); err != nil || request.Close {
			return
		}
	}
}

func bodylessProbe(request *http.Request) bool {
	return (request.Method == http.MethodGet || request.Method == http.MethodHead) && request.ContentLength == 0 &&
		len(request.TransferEncoding) == 0 && request.Header.Get("Expect") == ""
}
