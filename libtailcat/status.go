package main

import (
	"bufio"
	"context"
	"io"
	"net"
	"net/http"
	"strings"
	"time"
	"unicode"
)

var statusPingTimeout = 10 * time.Second

// serveStatus answers http://status.tailcat/: for each request, after its headers arrived, one fresh discovery
// ping, then 204 with the path it took. A failed ping closes the connection without any response, so the
// caller's test fails within its own budget instead of reading a late error page.
func (s *sidecar) serveStatus(conn net.Conn) {
	reader := bufio.NewReader(conn)
	for {
		request, err := http.ReadRequest(reader)
		if err != nil {
			return
		}
		io.Copy(io.Discard, request.Body)
		request.Body.Close()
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
			response = "HTTP/1.1 204 No Content\r\nX-Tailcat-Path: relay\r\nX-Tailcat-Relay: " + headerToken(result.DERPRegionCode) + "\r\n"
		}
		if request.Close {
			response += "Connection: close\r\n"
		}
		if _, err := io.WriteString(conn, response+"\r\n"); err != nil || request.Close {
			return
		}
	}
}

// headerToken keeps the letters, digits, dots, dashes and underscores of a relay code that comes from the address.
func headerToken(value string) string {
	return strings.Map(func(r rune) rune {
		if r < 0x80 && (r == '.' || r == '-' || r == '_' || unicode.IsLetter(r) || unicode.IsDigit(r)) {
			return r
		}
		return -1
	}, value)
}
