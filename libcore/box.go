package libcore

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"runtime/debug"
	"strings"
	"sync"

	"libcore/protocol/autoselect"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/certificate"
	"github.com/sagernet/sing-box/boxapi"
	"github.com/sagernet/sing-box/protocol/group"

	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/common/conntrack"
	"github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/experimental/cachefile"
	sblog "github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
	"github.com/sagernet/sing/service/pause"
	"golang.org/x/sys/unix"
)

// mainInstance is the core the service runs. mainAccess also guards protectCloser, so a core
// that is closing cannot stop the protect server of the core that replaced it.
var (
	mainAccess    sync.Mutex
	mainInstance  *BoxInstance
	protectCloser io.Closer
)

func VersionBox() string {
	version := []string{
		"sing-box: " + constant.Version,
		runtime.Version() + "@" + runtime.GOOS + "/" + runtime.GOARCH,
	}

	var tags string
	debugInfo, loaded := debug.ReadBuildInfo()
	if loaded {
		for _, setting := range debugInfo.Settings {
			switch setting.Key {
			case "-tags":
				tags = setting.Value
			}
		}
	}

	if tags != "" {
		version = append(version, tags)
	}

	return strings.Join(version, "\n")
}

func ResetAllConnections(system bool) {
	if system {
		conntrack.Close()
		log.Println("Reset system connections done")
	}
}

type BoxInstance struct {
	access sync.Mutex

	*box.Box
	ctx       context.Context
	cancel    context.CancelFunc
	state     int
	running   bool
	coreWork  sync.WaitGroup
	closeDone chan struct{}

	v2api        *boxapi.SbV2rayServer
	connections  *connectionTracker
	dnsFilter    *dnsFilter
	firewall     *firewall
	selector     *group.Selector
	automatic    *autoselect.Outbound
	pauseManager pause.Manager
	// The outbounds and endpoints as configured, for ResolveServer to find a connection's resolver.
	outbounds []option.Outbound
	endpoints []option.Endpoint
	// This core's own cache file directory, when its config names no cache file.
	cacheDir string
	// The cache file as configured, for ForgetSelected.
	cacheFile option.CacheFileOptions
	// A descriptor of the socket the core listens with on the app's local port: see HoldPort.
	holdsPort bool
	portHold  int
}

func NewSingBoxInstance(config string, localTransport LocalDNSTransport) (*BoxInstance, error) {
	return NewVpnBoxInstance(config, localTransport, "", "")
}

func NewFilteredSingBoxInstance(config string, localTransport LocalDNSTransport, policyJSON string) (*BoxInstance, error) {
	return NewVpnBoxInstance(config, localTransport, policyJSON, "")
}

// Apply VPN-only restrictions after parsing the final config, including custom profiles.
func NewVpnBoxInstance(config string, localTransport LocalDNSTransport, policyJSON, appBlocks string) (b *BoxInstance, err error) {
	defer deferPanicToError("NewSingBoxInstance", func(err_ error) { err = err_ })

	var filter *dnsFilter
	if policyJSON != "" {
		filter, err = newDNSFilter(policyJSON)
		if err != nil {
			return nil, err
		}
	}

	// create box context
	ctx, cancel := context.WithCancel(context.Background())
	var dnsRegistry adapter.DNSTransportRegistry = nekoboxAndroidDNSTransportRegistry(localTransport)
	if filter != nil {
		dnsRegistry = dnsRecoveryRegistry{dnsRegistry}
	}
	ctx = box.Context(ctx,
		nekoboxAndroidInboundRegistry(), nekoboxAndroidOutboundRegistry(), nekoboxAndroidEndpointRegistry(),
		dnsRegistry, nekoboxAndroidServiceRegistry(), certificate.NewRegistry(),
	)
	ctx = service.ContextWithDefaultRegistry(ctx)
	ctx = service.ContextWith[adapter.PlatformInterface](ctx, newBoxPlatformInterfaceWrapper())
	ctx = pause.WithDefaultManager(ctx)
	ctx = service.ContextWith[pause.Manager](ctx, networkAwakePauseManager{service.FromContext[pause.Manager](ctx)})

	// parse options
	var options option.Options
	err = options.UnmarshalJSONContext(ctx, []byte(config))
	if err != nil {
		cancel()
		return nil, fmt.Errorf("decode config: %v", err)
	}

	var fw *firewall
	if appBlocks != "" {
		if fw, err = applyAppBlocks(&options, appBlocks); err != nil {
			cancel()
			return nil, err
		}
	}

	// A config that sends the core's log to stderr gets it in the app's log, where the core's log
	// goes anyway: stderr has a file of its own here, for what prints with no lock, which is not
	// cut back while the process runs.
	if options.Log != nil && options.Log.Output == "stderr" {
		options.Log.Output = ""
	}

	// Every core has a cache file, whether or not it has a log writer: sing-box opens one at cache.db in the
	// working directory unless the config names one. Cores running side by side, as URL tests do, then queue for
	// its lock and fail with "initialize cache-file: timeout". A core whose config keeps no cache file of
	// its own gets one in its own directory, removed when it closes.
	// shortcut: a process killed while a test runs leaves its directory behind; sweep them at start if they pile up.
	cacheDir, err := ownCacheFile(&options)
	if err != nil {
		cancel()
		return nil, fmt.Errorf("cache file: %v", err)
	}
	options.Experimental.CacheFile.Enabled = true

	// Intercept DNS registration before the route manager captures its router.
	if filter != nil || fw != nil && len(fw.isolated) != 0 {
		ctx = service.ContextWithRegistry(ctx, &dnsFilterRegistry{service.RegistryFromContext(ctx), filter, fw})
	}
	instance, err := box.New(box.Options{
		Options:           options,
		Context:           ctx,
		PlatformLogWriter: platformLogWriter(options),
	})
	if err != nil {
		cancel()
		if cacheDir != "" {
			_ = os.RemoveAll(cacheDir)
		}
		return nil, fmt.Errorf("create service: %v", err)
	}
	if fw != nil {
		if err = fw.install(instance.Router()); err != nil {
			_ = instance.Close()
			cancel()
			if cacheDir != "" {
				_ = os.RemoveAll(cacheDir)
			}
			return nil, err
		}
	}

	b = &BoxInstance{
		Box:          instance,
		ctx:          ctx,
		cancel:       cancel,
		pauseManager: service.FromContext[pause.Manager](ctx),
		connections:  newConnectionTracker(),
		dnsFilter:    filter,
		firewall:     fw,
		outbounds:    options.Outbounds,
		endpoints:    options.Endpoints,
		cacheDir:     cacheDir,
		cacheFile:    *options.Experimental.CacheFile,
	}
	b.Box.Router().AppendTracker(b.connections)

	// selector
	if proxy, ok := b.Outbound().Outbound("proxy"); ok {
		b.selector, _ = proxy.(*group.Selector)
		b.automatic, _ = proxy.(*autoselect.Outbound)
	}

	return b, nil
}

func (b *BoxInstance) Start() (err error) {
	b.access.Lock()
	defer b.access.Unlock()

	defer deferPanicToError("box.Start", func(err_ error) { err = err_ })

	if b.state == 0 {
		b.state = 1
		registerTailscaleInterfaces()
		err = b.Box.Start()
		b.running = err == nil
		return err
	}
	return errors.New("already started")
}

func (b *BoxInstance) Close() (err error) {
	defer deferPanicToError("box.Close", func(err_ error) { err = err_ })

	b.access.Lock()
	if b.state == 2 {
		done := b.closeDone
		b.access.Unlock()
		if done != nil {
			<-done
		}
		return nil
	}
	b.state = 2
	b.running = false
	b.closeDone = make(chan struct{})
	done := b.closeDone
	b.access.Unlock()
	defer close(done)
	// Once the core has closed its own listener, and also when closing it panics: only then is the
	// port free again, for the next start.
	defer func() {
		if b.holdsPort {
			unix.Close(b.portHold)
		}
	}()

	b.SetDnsHistory(false)
	if b.firewall != nil {
		b.firewall.stop()
	}
	// Stop admission before cancellation; workers never need access to finish.
	if b.cancel != nil {
		b.cancel()
	}
	b.coreWork.Wait()

	// clear main instance
	mainAccess.Lock()
	if mainInstance == b {
		mainInstance = nil
		serveProtectLocked(false)
	}
	mainAccess.Unlock()

	// close box. A box whose Start failed has already closed itself, and closing it again
	// reports os.ErrClosed; that must not replace the start error or fail the teardown.
	if b.Box != nil {
		err := b.Box.Close()
		if b.cacheDir != "" {
			_ = os.RemoveAll(b.cacheDir)
		}
		if err != nil && !errors.Is(err, os.ErrClosed) {
			return err
		}
	}

	return nil
}

// ownCacheFile points a config that keeps no cache file of its own (none enabled, no path named) at one
// in a new directory of the working directory, and returns that directory. A config that enables one or
// names its path keeps it where sing-box puts it, with its rule sets and FakeIP data; it returns "".
func ownCacheFile(options *option.Options) (string, error) {
	if options.Experimental != nil && options.Experimental.CacheFile != nil &&
		(options.Experimental.CacheFile.Enabled || options.Experimental.CacheFile.Path != "") {
		return "", nil
	}
	dir, err := os.MkdirTemp(".", "core-cache-")
	if err != nil {
		return "", err
	}
	if options.Experimental == nil {
		options.Experimental = &option.ExperimentalOptions{}
	}
	if options.Experimental.CacheFile == nil {
		options.Experimental.CacheFile = &option.CacheFileOptions{}
	}
	options.Experimental.CacheFile.Path = filepath.Join(dir, "cache.db")
	return dir, nil
}

// networkAwakePauseManager never pauses the network. The platform's interface monitor is a stub that
// reports no default interface, so the network manager's only pause is the one at every start. A
// WireGuard device goes down on it and comes back on a new socket with a new handshake: the server
// answers the first handshake on the closed socket and drops the second, sent in the same timestamp
// tick, as a replay, so the device waits for its retry five seconds later.
type networkAwakePauseManager struct{ pause.Manager }

func (networkAwakePauseManager) NetworkPause() {}

func (b *BoxInstance) Sleep() {
	if b.pauseManager != nil {
		b.pauseManager.DevicePause()
	}
	// _ = b.Box.Router().ResetNetwork()
}

func (b *BoxInstance) Wake() {
	if b.pauseManager != nil {
		b.pauseManager.DeviceWake()
	}
}

func (b *BoxInstance) SetAsMain() {
	mainAccess.Lock()
	defer mainAccess.Unlock()
	mainInstance = b
	serveProtectLocked(true)
}

func (b *BoxInstance) SetV2rayStats(outbounds string) {
	b.access.Lock()
	defer b.access.Unlock()
	if b.v2api != nil {
		log.Println("duplicate call of SetV2rayStats")
		return
	}
	b.v2api = boxapi.NewSbV2rayServer(option.V2RayStatsServiceOptions{
		Enabled:   true,
		Outbounds: strings.Split(outbounds, "\n"),
	})
	b.Box.Router().AppendTracker(b.v2api.StatsService())
}

func (b *BoxInstance) QueryStats(tag, direct string) int64 {
	if b.v2api == nil {
		return 0
	}
	total := b.v2api.QueryStats(fmt.Sprintf("outbound>>>%s>>>traffic>>>%s", tag, direct))
	if b.automatic != nil {
		total += b.automatic.QueryStats(tag, direct)
	}
	return total
}

// HoldPort keeps the socket this core listens with on port, the app's local port, open until the
// core is closed, and reports whether it found that socket. The core gives a listener up after an
// accept error it does not retry and runs on without it; the port would then be whoever's binds
// it next. Held, it stays this process's for as long as this core runs: a connection made to it
// has reached this core's socket and nothing else, though after such an error it waits there
// unanswered.
func (b *BoxInstance) HoldPort(port int32) bool {
	b.access.Lock()
	defer b.access.Unlock()
	if b.state != 1 {
		return false
	}
	if !b.holdsPort {
		if held := holdListener(port); held >= 0 {
			b.holdsPort, b.portHold = true, held
		}
	}
	return b.holdsPort
}

// ForgetSelected takes out of the cache file what the "proxy" selector was last switched to, so
// that the core starts with the outbound its config names. For before Start: a selector takes up
// what the cache file holds while the core starts, ahead of the listeners, and a switch made
// after the start would leave what was accepted meanwhile on the other outbound. The cache file
// is opened as the core will open it, and closed again.
func (b *BoxInstance) ForgetSelected() (err error) {
	defer deferPanicToError("box.ForgetSelected", func(err_ error) { err = err_ })
	logger := sblog.NewNOPFactory().NewLogger("cache-file")
	scope := adapter.NewScope(b.ctx, logger)
	defer scope.Close()
	file := cachefile.New(b.ctx, logger, b.cacheFile)
	if err := file.Start(adapter.StartStateInitialize, scope); err != nil {
		return err
	}
	return file.StoreSelected("proxy", "")
}

func (b *BoxInstance) SelectOutbound(tag string) bool {
	if b.selector != nil {
		return b.selector.SelectOutbound(tag)
	}
	return false
}

// SelectedOutbound returns the member tag the "proxy" group (selector or urltest) routes TCP
// through, or "" when the config has no such group.
func (b *BoxInstance) SelectedOutbound() string {
	proxy, ok := b.Outbound().Outbound("proxy")
	if !ok {
		return ""
	}
	if outboundGroup, ok := proxy.(adapter.OutboundGroup); ok {
		if selected := outboundGroup.Selected(N.NetworkTCP); selected != nil {
			return selected.Tag()
		}
	}
	return ""
}

func UrlTest(i *BoxInstance, link string, timeout int32) (latency int32, err error) {
	defer deferPanicToError("box.UrlTest", func(err_ error) { err = err_ })
	if i == nil {
		mainAccess.Lock()
		i = mainInstance
		mainAccess.Unlock()
	}
	if i == nil {
		// no core: test the direct route
		return urlTest(context.Background(), boxapi.CreateProxyHttpClient(nil, nil), link, timeout)
	}
	lifetime, release, err := i.admitCoreWork()
	if err != nil {
		return 0, err
	}
	defer release()
	var connectionTracker adapter.ConnectionTracker
	if i.v2api != nil {
		connectionTracker = i.v2api.StatsService()
	}
	client := boxapi.CreateProxyHttpClient(i.Box, connectionTracker)
	admitDials(i, lifetime, client.Transport.(*http.Transport))
	return urlTest(lifetime, client, link, timeout)
}

// FetchText reads a short answer from link through the instance's route, as UrlTest reaches its link: for a
// test instance, through the profile under test. The Proxies screen reads the address a proxy leaves from.
func FetchText(i *BoxInstance, link string, timeout int32) (text string, err error) {
	defer deferPanicToError("box.FetchText", func(err_ error) { err = err_ })
	if i == nil {
		return "", errors.New("no instance")
	}
	lifetime, release, err := i.admitCoreWork()
	if err != nil {
		return "", err
	}
	defer release()
	client := boxapi.CreateProxyHttpClient(i.Box, nil)
	admitDials(i, lifetime, client.Transport.(*http.Transport))
	return fetchText(lifetime, client, link, timeout)
}

// dialEnteredForTest, when set, runs in every admitted dial before it dials: tests hold a dial there.
var dialEnteredForTest func()

// admitDials makes every dial of transport core work of i that ends with lifetime. The HTTP transport dials in
// goroutines of its own, which a request that returns does not wait for, and Close must not close the core under
// one of them.
func admitDials(i *BoxInstance, lifetime context.Context, transport *http.Transport) {
	dial := transport.DialContext
	transport.DialContext = func(ctx context.Context, network, address string) (net.Conn, error) {
		_, release, err := i.admitCoreWork()
		if err != nil {
			return nil, err
		}
		defer release()
		ctx, cancel := context.WithCancel(ctx)
		defer cancel()
		defer context.AfterFunc(lifetime, cancel)()
		if dialEnteredForTest != nil {
			dialEnteredForTest()
		}
		return dial(ctx, network, address)
	}
}

// admitCoreWork admits a request through a running instance as core work: its context ends when the instance
// starts closing, and Close waits for release before it closes the core.
func (i *BoxInstance) admitCoreWork() (context.Context, func(), error) {
	i.access.Lock()
	defer i.access.Unlock()
	lifetime, release, err := i.admitCoreWorkLocked()
	if err != nil {
		return nil, nil, errors.New("the core is not running")
	}
	return lifetime, release, nil
}

// ServeProtect keeps socket protection available to the UI process while the kill switch holds
// the tun with no core running; SetAsMain replaces the server once a core starts again.
func ServeProtect(start bool) {
	mainAccess.Lock()
	defer mainAccess.Unlock()
	serveProtectLocked(start)
}

// serveProtectLocked replaces the protect server; the caller holds mainAccess.
func serveProtectLocked(start bool) {
	if protectCloser != nil {
		protectCloser.Close()
		protectCloser = nil
	}
	if start {
		protectCloser = serveProtect("protect_path", func(fd int) error {
			return intfBox.AutoDetectInterfaceControl(int32(fd))
		})
	}
}
