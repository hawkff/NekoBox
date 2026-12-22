package libcore

import (
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// portGuard answers a client that asks whether its start still runs: yes to the first sameFor
// questions, no from then on. It counts the questions.
type portGuard struct {
	sameFor int32
	asked   atomic.Int32
}

func (g *portGuard) SameStart() bool {
	return g.asked.Add(1) <= g.sameFor
}

const always = 1 << 30

// A client set up in a start of the service asks, for each connection to the local port, whether
// that start still runs. When it does not, whatever listens there by now is sent no byte, and
// the request does not go around the proxy either, with or without the direct HTTP/3 path.
func TestARequestEndsWhenTheStartItWasSetUpInNoLongerRuns(t *testing.T) {
	for _, portTaken := range []bool{true, false} {
		for _, h3 := range []bool{false, true} {
			t.Run("taken="+strconv.FormatBool(portTaken)+" h3="+strconv.FormatBool(h3), func(t *testing.T) {
				var directConnections atomic.Int32
				target := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
					w.WriteHeader(http.StatusOK)
				}))
				target.Config.ConnState = func(_ net.Conn, state http.ConnState) {
					if state == http.StateNew {
						directConnections.Add(1)
					}
				}
				target.Start()
				defer target.Close()

				listener, err := net.Listen("tcp", "127.0.0.1:0")
				if err != nil {
					t.Fatal(err)
				}
				defer listener.Close()
				// What the port's new holder is sent by the one client that connects.
				received := make(chan []byte, 1)
				if portTaken {
					go func() {
						conn, err := listener.Accept()
						if err != nil {
							return
						}
						defer conn.Close()
						_ = conn.SetDeadline(time.Now().Add(raceTestTimeout))
						sent, _ := io.ReadAll(conn)
						received <- sent
					}()
				} else {
					listener.Close()
				}

				guard := &portGuard{}
				client := NewHttpClient().(*httpClient)
				defer client.Close()
				client.ThroughSocks5(int32(listener.Addr().(*net.TCPAddr).Port), "user", "password", guard)
				if h3 {
					client.TryH3Direct()
				}
				request := client.NewRequest()
				if err := request.SetURL(target.URL); err != nil {
					t.Fatal(err)
				}
				response, err := request.Execute()
				if response != nil {
					_, _ = response.GetContentLimited(1024)
					t.Error("the request returned a response")
				}
				if !errors.Is(err, errOwnPortGone) {
					t.Errorf("request error = %v, want %v", err, errOwnPortGone)
				}
				if asked := guard.asked.Load(); asked != 1 {
					t.Errorf("the guard was asked %d times", asked)
				}
				if directConnections.Load() != 0 {
					t.Error("the request went around the proxy")
				}
				if portTaken {
					select {
					case sent := <-received:
						if len(sent) != 0 {
							t.Errorf("the port's new holder was sent %q", sent)
						}
					case <-time.After(2 * raceTestTimeout):
						t.Fatal("the connection to the port's new holder was not closed")
					}
				}
			})
		}
	}
}

// The start a client was set up in still runs, and its port fails the request. No connection can
// be made: the core holds the port and no longer takes connections there. Or the core answers
// that it cannot connect the request, as with a server that cannot be reached. Or it closes the
// connection under the handshake, as a switch to another server does. The request fails each
// time. It does not go around the proxy, with or without the direct HTTP/3 path.
func TestARequestDoesNotGoAroundAPortOfItsStartThatFailsIt(t *testing.T) {
	for _, port := range []string{"takes no connection", "cannot connect the request", "closes the connection"} {
		for _, h3 := range []bool{false, true} {
			t.Run(port+" h3="+strconv.FormatBool(h3), func(t *testing.T) {
				var directConnections atomic.Int32
				target := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
					w.WriteHeader(http.StatusOK)
				}))
				target.Config.ConnState = func(_ net.Conn, state http.ConnState) {
					if state == http.StateNew {
						directConnections.Add(1)
					}
				}
				target.Start()
				defer target.Close()
				listener, err := net.Listen("tcp", "127.0.0.1:0")
				if err != nil {
					t.Fatal(err)
				}
				defer listener.Close()
				if port == "takes no connection" {
					// A port nothing listens on stands in for one whose queue is full: no connection either way.
					listener.Close()
				} else {
					go func() {
						for {
							conn, err := listener.Accept()
							if err != nil {
								return
							}
							if port == "cannot connect the request" {
								// No login asked; then the request, to an IPv4 address, and the answer
								// that the connection was refused.
								_ = conn.SetDeadline(time.Now().Add(raceTestTimeout))
								var asked [10]byte
								if _, err := io.ReadFull(conn, asked[:3]); err == nil {
									_, _ = conn.Write([]byte{5, 0})
								}
								if _, err := io.ReadFull(conn, asked[:]); err == nil {
									_, _ = conn.Write([]byte{5, 5, 0, 1, 0, 0, 0, 0, 0, 0})
								}
							}
							conn.Close()
						}
					}()
				}

				guard := &portGuard{sameFor: always}
				client := NewHttpClient().(*httpClient)
				defer client.Close()
				client.ThroughSocks5(int32(listener.Addr().(*net.TCPAddr).Port), "", "", guard)
				if h3 {
					client.TryH3Direct()
				}
				request := client.NewRequest()
				if err := request.SetURL(target.URL); err != nil {
					t.Fatal(err)
				}
				response, err := request.Execute()
				if response != nil {
					_, _ = response.GetContentLimited(1024)
					t.Error("the request returned a response")
				}
				if err == nil || errors.Is(err, errOwnPortGone) {
					t.Errorf("request error = %v, want the port's failure", err)
				}
				if directConnections.Load() != 0 {
					t.Error("the request went around the proxy")
				}
			})
		}
	}
}

// A handshake the port does not complete closes the socket and ends the dial: with the
// handshake's own error while the start runs, and saying so when it has ended.
func TestSocksHandshakeFailureAndCancellationCloseSocket(t *testing.T) {
	for _, name := range []string{"rejected", "canceled", "rejected as the start ended"} {
		cancelHandshake := name == "canceled"
		t.Run(name, func(t *testing.T) {
			listener, err := net.Listen("tcp", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer listener.Close()
			client := NewHttpClient().(*httpClient)
			defer client.Close()
			guard := &portGuard{sameFor: always}
			if name == "rejected as the start ended" {
				guard.sameFor = 1
			}
			client.ThroughSocks5(int32(listener.Addr().(*net.TCPAddr).Port), "", "", guard)
			ctx, cancel := context.WithTimeout(context.Background(), raceTestTimeout)
			defer cancel()
			result := make(chan error, 1)
			go func() {
				conn, err := client.h1h2Transport.DialContext(ctx, "tcp", "example.invalid:443")
				if conn != nil {
					conn.Close()
				}
				result <- err
			}()
			if err := listener.(*net.TCPListener).SetDeadline(time.Now().Add(raceTestTimeout)); err != nil {
				t.Fatal(err)
			}
			conn, err := listener.Accept()
			if err != nil {
				t.Fatal(err)
			}
			defer conn.Close()
			if err := conn.SetDeadline(time.Now().Add(raceTestTimeout)); err != nil {
				t.Fatal(err)
			}
			var request [3]byte
			if _, err := io.ReadFull(conn, request[:]); err != nil {
				t.Fatal(err)
			}
			var wantErr error
			if name == "rejected as the start ended" {
				wantErr = errOwnPortGone
			}
			if cancelHandshake {
				cancel()
				wantErr = context.Canceled
			} else if _, err := conn.Write([]byte{5, 255}); err != nil {
				t.Fatal(err)
			}
			select {
			case err := <-result:
				if wantErr == nil {
					if err == nil || errors.Is(err, errOwnPortGone) {
						t.Fatalf("dial error = %v, want the handshake's own", err)
					}
				} else if !errors.Is(err, wantErr) {
					t.Fatalf("dial error = %v, want %v", err, wantErr)
				}
			case <-time.After(raceTestTimeout):
				t.Fatal("SOCKS handshake did not finish")
			}
			if _, err := conn.Read(request[:]); !errors.Is(err, io.EOF) {
				t.Fatalf("failed handshake socket was not closed: %v", err)
			}
		})
	}
}

func TestSocksHandshakeTimeoutDoesNotFallback(t *testing.T) {
	for _, h3 := range []bool{false, true} {
		t.Run("h3="+strconv.FormatBool(h3), func(t *testing.T) {
			t.Parallel()
			var directConnections atomic.Int32
			target := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
				w.WriteHeader(http.StatusOK)
			}))
			target.Config.ConnState = func(_ net.Conn, state http.ConnState) {
				if state == http.StateNew {
					directConnections.Add(1)
				}
			}
			target.Start()
			defer target.Close()

			listener, err := net.Listen("tcp", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer listener.Close()
			closed := make(chan error, 1)
			go func() {
				conn, err := listener.Accept()
				if err != nil {
					closed <- err
					return
				}
				defer conn.Close()
				if err = conn.SetDeadline(time.Now().Add(defaultHTTPDialTimeout + 5*time.Second)); err == nil {
					_, err = io.Copy(io.Discard, conn)
				}
				closed <- err
			}()

			client := NewHttpClient().(*httpClient)
			defer client.Close()
			client.h1h2Client.Timeout = defaultHTTPDialTimeout + 5*time.Second
			// A start that still runs changes nothing in what follows.
			guard := &portGuard{sameFor: always}
			client.ThroughSocks5(int32(listener.Addr().(*net.TCPAddr).Port), "", "", guard)
			if h3 {
				client.TryH3Direct()
			}
			request := client.NewRequest()
			if err := request.SetURL(target.URL); err != nil {
				t.Fatal(err)
			}
			response, err := request.Execute()
			if response != nil {
				_, _ = response.GetContentLimited(1024)
				t.Error("handshake timeout returned a response")
			}
			if !errors.Is(err, os.ErrDeadlineExceeded) {
				t.Errorf("request error = %v, want socket deadline exceeded", err)
			}
			if directConnections.Load() != 0 {
				t.Error("handshake timeout dialed the destination directly")
			}
			// Once for the connection, and once for what the error is to say.
			if asked := guard.asked.Load(); asked != 2 {
				t.Errorf("the guard was asked %d times", asked)
			}
			select {
			case err := <-closed:
				if err != nil {
					t.Errorf("SOCKS socket did not close cleanly: %v", err)
				}
			case <-time.After(raceTestTimeout):
				t.Fatal("SOCKS socket was not closed")
			}
		})
	}
}

const raceTestTimeout = 2 * time.Second

type trackingReadCloser struct {
	reader io.Reader
	closed chan struct{}
	once   sync.Once
}

func newTrackingReadCloser(content string) *trackingReadCloser {
	return &trackingReadCloser{
		reader: strings.NewReader(content),
		closed: make(chan struct{}),
	}
}

func (r *trackingReadCloser) Read(p []byte) (int, error) {
	return r.reader.Read(p)
}

func (r *trackingReadCloser) Close() error {
	r.once.Do(func() { close(r.closed) })
	return nil
}

type httpRaceResult struct {
	response *http.Response
	err      error
}

func waitForSignal(t *testing.T, signal <-chan struct{}, description string) {
	t.Helper()
	select {
	case <-signal:
	case <-time.After(raceTestTimeout):
		t.Fatalf("timed out waiting for %s", description)
	}
}

func waitForWorkers(t *testing.T, workers *sync.WaitGroup) {
	t.Helper()
	done := make(chan struct{})
	go func() {
		workers.Wait()
		close(done)
	}()
	waitForSignal(t, done, "request functions")
}

func waitForRaceResult(t *testing.T, resultCh <-chan httpRaceResult) httpRaceResult {
	t.Helper()
	select {
	case result := <-resultCh:
		return result
	case <-time.After(raceTestTimeout):
		t.Fatal("timed out waiting for request race")
		return httpRaceResult{}
	}
}

func assertBodyClosed(t *testing.T, body *trackingReadCloser) {
	t.Helper()
	waitForSignal(t, body.closed, "response body close")
}

func TestRaceHTTPRequestsTimeoutCancelsWorkersAndClosesBodies(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 300*time.Millisecond)
	defer cancel()

	firstBody := newTrackingReadCloser("first")
	secondBody := newTrackingReadCloser("second")
	var workers sync.WaitGroup
	workers.Add(2)

	blockedRequest := func(body *trackingReadCloser) requestFunc {
		return func(requestCtx context.Context) (*http.Response, error) {
			defer workers.Done()
			<-requestCtx.Done()
			return &http.Response{StatusCode: http.StatusOK, Body: body}, nil
		}
	}

	resultCh := make(chan httpRaceResult, 1)
	go func() {
		response, err := raceHTTPRequests(ctx, []labeledRequestFunc{
			{label: "first", request: blockedRequest(firstBody)},
			{label: "second", request: blockedRequest(secondBody)},
		})
		resultCh <- httpRaceResult{response: response, err: err}
	}()

	result := waitForRaceResult(t, resultCh)
	if result.response != nil {
		t.Fatal("timeout returned a response")
	}
	if !errors.Is(result.err, context.DeadlineExceeded) {
		t.Fatalf("timeout error = %v, want context deadline exceeded", result.err)
	}
	waitForWorkers(t, &workers)
	assertBodyClosed(t, firstBody)
	assertBodyClosed(t, secondBody)
}

func TestRaceHTTPRequestsEmptyResponse(t *testing.T) {
	response, err := raceHTTPRequests(context.Background(), []labeledRequestFunc{
		{
			label: "empty",
			request: func(context.Context) (*http.Response, error) {
				return nil, nil
			},
		},
	})

	if response != nil {
		t.Fatal("empty result returned a response")
	}
	if err == nil || !strings.Contains(err.Error(), "empty response") {
		t.Fatalf("empty result error = %v, want empty response", err)
	}
}

func TestRaceHTTPRequestsWorkerPanicIsReturned(t *testing.T) {
	response, err := raceHTTPRequests(context.Background(), []labeledRequestFunc{
		{
			label: "panicked",
			request: func(context.Context) (*http.Response, error) {
				panic("worker panic")
			},
		},
	})

	if response != nil {
		t.Fatal("panicked request returned a response")
	}
	if err == nil || !strings.Contains(err.Error(), "panicked: http panic: worker panic") {
		t.Fatalf("panic error = %v, want labeled worker panic", err)
	}
}

func TestExecuteReturnsAPanicAsAnError(t *testing.T) {
	client := NewHttpClient()
	defer client.Close()
	client.TryH3Direct()
	// With no URL set.
	if response, err := client.NewRequest().Execute(); response != nil || err == nil {
		t.Fatalf("got %v, %v; want an error", response, err)
	}
}

// quicListeners counts the goroutines that read the sockets of QUIC transports.
func quicListeners() int {
	stacks := make([]byte, 4<<20)
	return strings.Count(string(stacks[:runtime.Stack(stacks, true)]), "quic-go.(*Transport).listen(")
}

func TestAFailedDirectHTTP3RequestClosesItsSocket(t *testing.T) {
	// A bound socket that never answers, and no TCP listener on its port.
	silent, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer silent.Close()
	before := quicListeners()
	client := NewHttpClient()
	defer client.Close()
	client.TryH3Direct()
	if err := client.SetTimeoutMs(500); err != nil {
		t.Fatal(err)
	}
	request := client.NewRequest()
	if err := request.SetURL("https://" + silent.LocalAddr().String()); err != nil {
		t.Fatal(err)
	}
	if _, err := request.Execute(); err == nil {
		t.Fatal("a request nothing answers succeeded")
	}
	_ = silent.SetReadDeadline(time.Now().Add(time.Second))
	if _, _, err := silent.ReadFrom(make([]byte, 2048)); err != nil {
		t.Fatal("no HTTP/3 attempt was made:", err)
	}
	if after := quicListeners(); after > before {
		t.Fatalf("%d QUIC sockets are still read, %d before the request", after, before)
	}
}

func TestRaceHTTPRequestsFirstSuccessCancelsLoserAndKeepsWinnerReadable(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	winnerBody := newTrackingReadCloser("winner")
	lateBody := newTrackingReadCloser("late")
	lateStarted := make(chan struct{})
	lateReturned := make(chan struct{})
	var winnerRequestDone <-chan struct{}

	response, err := raceHTTPRequests(ctx, []labeledRequestFunc{
		{
			label: "winner",
			request: func(requestCtx context.Context) (*http.Response, error) {
				winnerRequestDone = requestCtx.Done()
				<-lateStarted
				return &http.Response{StatusCode: http.StatusOK, Body: winnerBody}, nil
			},
		},
		{
			label: "late",
			request: func(requestCtx context.Context) (*http.Response, error) {
				close(lateStarted)
				<-requestCtx.Done()
				close(lateReturned)
				return &http.Response{StatusCode: http.StatusOK, Body: lateBody}, nil
			},
		},
	})
	if err != nil {
		cancel()
		t.Fatalf("request race failed: %v", err)
	}
	if response == nil {
		cancel()
		t.Fatal("request race returned no response")
	}

	waitForSignal(t, lateReturned, "late request function")
	assertBodyClosed(t, lateBody)
	cancel()

	select {
	case <-winnerBody.closed:
		t.Fatal("winning response body was closed")
	case <-winnerRequestDone:
		t.Fatal("winning request context was canceled before body close")
	default:
	}

	content, err := io.ReadAll(response.Body)
	if err != nil {
		t.Fatalf("read winning body: %v", err)
	}
	if string(content) != "winner" {
		t.Fatalf("winning body = %q, want winner", content)
	}
	if err := response.Body.Close(); err != nil {
		t.Fatalf("close winning body: %v", err)
	}
	waitForSignal(t, winnerRequestDone, "winning request cancellation")
}

func TestRaceHTTPRequestsRealWinnerBodySurvivesParentCancellation(t *testing.T) {
	loserStarted := make(chan struct{})
	loserStopped := make(chan struct{})
	releaseWinnerBody := make(chan struct{})
	var releaseOnce sync.Once
	releaseWinner := func() { releaseOnce.Do(func() { close(releaseWinnerBody) }) }

	server := httptest.NewServer(http.HandlerFunc(func(writer http.ResponseWriter, request *http.Request) {
		switch request.URL.Path {
		case "/winner":
			<-loserStarted
			writer.WriteHeader(http.StatusOK)
			writer.(http.Flusher).Flush()
			<-releaseWinnerBody
			_, _ = io.WriteString(writer, "winner")
		case "/loser":
			close(loserStarted)
			<-request.Context().Done()
			close(loserStopped)
		default:
			http.NotFound(writer, request)
		}
	}))
	defer server.Close()
	defer releaseWinner()

	ctx, cancel := context.WithCancel(context.Background())
	request := func(path string) requestFunc {
		return func(requestCtx context.Context) (*http.Response, error) {
			req, err := http.NewRequestWithContext(requestCtx, http.MethodGet, server.URL+path, nil)
			if err != nil {
				return nil, err
			}
			return server.Client().Do(req)
		}
	}

	response, err := raceHTTPRequests(ctx, []labeledRequestFunc{
		{label: "winner", request: request("/winner")},
		{label: "loser", request: request("/loser")},
	})
	if err != nil {
		cancel()
		t.Fatalf("request race failed: %v", err)
	}
	if response == nil {
		cancel()
		t.Fatal("request race returned no real response")
	}
	waitForSignal(t, loserStopped, "real losing request cancellation")

	cancel()
	releaseWinner()
	content, err := io.ReadAll(response.Body)
	if err != nil {
		t.Fatalf("read real winning body after parent cancellation: %v", err)
	}
	if string(content) != "winner" {
		t.Fatalf("real winning body = %q, want winner", content)
	}
	if err := response.Body.Close(); err != nil {
		t.Fatalf("close real winning body: %v", err)
	}
}

func TestRaceHTTPRequestsFailureAndDeadlineAreRetained(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 300*time.Millisecond)
	defer cancel()

	workerErr := errors.New("worker failed")
	failureReturned := make(chan struct{})
	response, err := raceHTTPRequests(ctx, []labeledRequestFunc{
		{
			label: "failed",
			request: func(context.Context) (*http.Response, error) {
				close(failureReturned)
				return nil, workerErr
			},
		},
		{
			label: "blocked",
			request: func(requestCtx context.Context) (*http.Response, error) {
				<-failureReturned
				<-requestCtx.Done()
				return nil, requestCtx.Err()
			},
		},
	})

	if response != nil {
		t.Fatal("failed request race returned a response")
	}
	if !errors.Is(err, workerErr) {
		t.Fatalf("request race error = %v, want worker failure", err)
	}
	if !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("request race error = %v, want deadline exceeded", err)
	}
}

func TestRaceHTTPRequestsAllFailuresAreJoined(t *testing.T) {
	firstErr := errors.New("first failure")
	secondErr := errors.New("second failure")
	response, err := raceHTTPRequests(context.Background(), []labeledRequestFunc{
		{
			label: "first",
			request: func(context.Context) (*http.Response, error) {
				return nil, firstErr
			},
		},
		{
			label: "second",
			request: func(context.Context) (*http.Response, error) {
				return nil, secondErr
			},
		},
	})

	if response != nil {
		t.Fatal("failed request race returned a response")
	}
	if err == nil {
		t.Fatal("all-failed request race returned a nil error")
	}
	if !errors.Is(err, firstErr) || !errors.Is(err, secondErr) {
		t.Fatalf("joined error = %v, want both worker errors", err)
	}
}

func TestRaceHTTPRequestsRejectsNonOKAndClosesBody(t *testing.T) {
	body := newTrackingReadCloser("rejected")
	response, err := raceHTTPRequests(context.Background(), []labeledRequestFunc{
		{
			label: "http(s)",
			request: func(context.Context) (*http.Response, error) {
				return &http.Response{
					StatusCode: http.StatusTeapot,
					Status:     "418 I'm a teapot",
					Body:       body,
				}, nil
			},
		},
	})

	if response != nil {
		t.Fatal("non-200 request returned a response")
	}
	if err == nil || !strings.Contains(err.Error(), "rejected") {
		t.Fatalf("non-200 error = %v, want response body text", err)
	}
	assertBodyClosed(t, body)
}

func TestCheckRedirectKeepsCustomHeadersOnlyOnTheSameHTTPSHost(t *testing.T) {
	request := &httpRequest{request: http.Request{Header: http.Header{}}}
	request.SetHeader("X-HWID", "device")
	first, _ := http.NewRequest(http.MethodGet, "https://sub.example/path", nil)

	cases := map[string]bool{
		"https://sub.example/next":      true,
		"https://SUB.example:443/next":  true,
		"https://sub.example:8443/next": false,
		"https://other.example/next":    false,
		"https://sub.example.net/next":  false,
		"https://a.sub.example/next":    false,
	}
	for target, kept := range cases {
		redirect, _ := http.NewRequest(http.MethodGet, target, nil)
		redirect.Header.Set("X-HWID", "device")
		redirect.Header.Set("Authorization", "Basic dXNlcjpwYXNz")
		redirect.Header.Set("Cookie", "session=1")
		redirect.Header.Set("Referer", "https://sub.example/path")
		redirect.Header.Set("User-Agent", "ua")
		if err := request.checkRedirect(redirect, []*http.Request{first}); err != nil {
			t.Fatalf("%s: %v", target, err)
		}
		for _, key := range []string{"X-HWID", "Authorization", "Cookie", "Referer"} {
			if got := redirect.Header.Get(key) != ""; got != kept {
				t.Fatalf("%s: %s kept = %v, want %v", target, key, got, kept)
			}
		}
		if redirect.Header.Get("User-Agent") != "ua" {
			t.Fatalf("%s: User-Agent was dropped", target)
		}
	}

	// Leaving HTTPS stops the chain, also after an HTTPS hop of a chain that began in the clear.
	for _, chain := range [][]string{
		{"https://sub.example/path", "http://sub.example/next"},
		{"https://sub.example/path", "https://other.example/next", "http://other.example/last"},
		{"http://plain.example/path", "https://sub.example/next", "http://sub.example/last"},
	} {
		var via []*http.Request
		for _, hop := range chain[:len(chain)-1] {
			previous, _ := http.NewRequest(http.MethodGet, hop, nil)
			via = append(via, previous)
		}
		redirect, _ := http.NewRequest(http.MethodGet, chain[len(chain)-1], nil)
		if err := request.checkRedirect(redirect, via); !errors.Is(err, errRedirectDowngrade) {
			t.Fatalf("%v: got %v, want a refused downgrade", chain, err)
		}
	}
	// Back on the first origin after another one, the credentials return but the Referer, the
	// intermediary's URL, does not.
	relay, _ := http.NewRequest(http.MethodGet, "https://relay.example/hop", nil)
	back, _ := http.NewRequest(http.MethodGet, "https://sub.example/final", nil)
	back.Header.Set("X-HWID", "device")
	back.Header.Set("Referer", "https://relay.example/hop")
	if err := request.checkRedirect(back, []*http.Request{first, relay}); err != nil {
		t.Fatal(err)
	}
	if back.Header.Get("Referer") != "" || back.Header.Get("X-HWID") == "" {
		t.Fatal("return hop kept the intermediary Referer or lost the device header")
	}

	plain, _ := http.NewRequest(http.MethodGet, "http://plain.example/path", nil)
	upgrade, _ := http.NewRequest(http.MethodGet, "http://plain.example/next", nil)
	if err := request.checkRedirect(upgrade, []*http.Request{plain}); err != nil {
		t.Fatalf("plain HTTP chain refused: %v", err)
	}

	via := make([]*http.Request, 10)
	for i := range via {
		via[i] = first
	}
	if err := request.checkRedirect(first, via); err == nil {
		t.Fatal("ten redirects did not stop the chain")
	}
}

func TestAllowInsecureSkipsVerificationOnlyForItsClient(t *testing.T) {
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte("ok"))
	}))
	defer server.Close()
	get := func(client HTTPClient) error {
		defer client.Close()
		request := client.NewRequest()
		if err := request.SetURL(server.URL); err != nil {
			t.Fatal(err)
		}
		_, err := request.Execute()
		return err
	}
	insecure := NewHttpClient()
	insecure.AllowInsecure()
	if err := get(insecure); err != nil {
		t.Fatalf("insecure client: %v", err)
	}
	if err := get(NewHttpClient()); err == nil {
		t.Fatal("a client without AllowInsecure accepted an untrusted certificate")
	}
}
