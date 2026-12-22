package libcore

import (
	"context"
	"encoding/json"
	"fmt"
	"libcore/procfs"
	"log"
	"net/netip"
	"os"
	"strings"
	"syscall"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/experimental/clashmode"
	sblog "github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	tun "github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/logger"
)

// boxPlatformInterfaceWrapper implements adapter.PlatformInterface. A fresh
// instance is created per BoxInstance (see newBoxPlatformInterfaceWrapper) so
// the per-open myTunAddress state is never shared across concurrent instances
// (e.g. an overlapping stop/start), avoiding a data race on the field.
type boxPlatformInterfaceWrapper struct {
	// myTunAddress is captured from the tun options in OpenInterface so the
	// router can answer MyInterfaceAddress() without enumerating interfaces.
	myTunAddress []netip.Addr
}

func newBoxPlatformInterfaceWrapper() *boxPlatformInterfaceWrapper {
	return &boxPlatformInterfaceWrapper{}
}

func (w *boxPlatformInterfaceWrapper) Initialize(networkManager adapter.NetworkManager) error {
	return nil
}

func (w *boxPlatformInterfaceWrapper) UsePlatformAutoDetectInterfaceControl() bool {
	return true
}

func (w *boxPlatformInterfaceWrapper) AutoDetectInterfaceControl(fd int) error {
	if intfBox == nil {
		return fmt.Errorf("socket protection platform is not initialized")
	}
	return intfBox.AutoDetectInterfaceControl(int32(fd))
}

func (w *boxPlatformInterfaceWrapper) UsePlatformInterface() bool {
	return true
}

func (w *boxPlatformInterfaceWrapper) OpenInterface(options *tun.Options, platformOptions option.TunPlatformOptions) (tun.Tun, error) {
	if len(options.IncludeUID) > 0 || len(options.ExcludeUID) > 0 {
		return nil, E.New("android: unsupported uid options")
	}
	if len(options.IncludeAndroidUser) > 0 {
		return nil, E.New("android: unsupported android_user option")
	}
	a, _ := json.Marshal(options)
	b, _ := json.Marshal(platformOptions)
	tunFd, err := intfBox.OpenTun(string(a), string(b))
	if err != nil {
		return nil, fmt.Errorf("intfBox.OpenTun: %v", err)
	}
	// Do you want to close it?
	tunFd, err = syscall.Dup(tunFd)
	if err != nil {
		return nil, fmt.Errorf("syscall.Dup: %v", err)
	}
	//
	options.FileDescriptor = int(tunFd)
	w.myTunAddress = myTunAddress(options)
	return tun.New(*options)
}

// myTunAddress collects the tun interface addresses (mirrors upstream libbox).
func myTunAddress(options *tun.Options) []netip.Addr {
	addresses := make([]netip.Addr, 0, len(options.Inet4Address)+len(options.Inet6Address))
	for _, prefix := range options.Inet4Address {
		addresses = append(addresses, prefix.Addr())
	}
	for _, prefix := range options.Inet6Address {
		addresses = append(addresses, prefix.Addr())
	}
	return addresses
}

func (w *boxPlatformInterfaceWrapper) MyInterfaceAddress() []netip.Addr {
	return w.myTunAddress
}

func (w *boxPlatformInterfaceWrapper) UsePlatformDefaultInterfaceMonitor() bool {
	return true
}

func (w *boxPlatformInterfaceWrapper) CreateDefaultInterfaceMonitor(l logger.Logger) tun.DefaultInterfaceMonitor {
	return &interfaceMonitorStub{}
}

func (w *boxPlatformInterfaceWrapper) UsePlatformNetworkInterfaces() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) NetworkInterfaces() ([]adapter.NetworkInterface, error) {
	return nil, E.New("android: platform network interfaces unsupported")
}

func (w *boxPlatformInterfaceWrapper) UnderNetworkExtension() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) UnderAppStore() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) NetworkExtensionIncludeAllNetworks() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) ClearDNSCache() {
}

func (w *boxPlatformInterfaceWrapper) RequestPermissionForWIFIState() error {
	return nil
}

func (w *boxPlatformInterfaceWrapper) UsePlatformWIFIMonitor() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) ReadWIFIState(ctx context.Context) adapter.WIFIState {
	state := strings.Split(intfBox.WIFIState(), ",")
	if len(state) < 2 {
		return adapter.WIFIState{}
	}
	return adapter.WIFIState{
		SSID:  state[0],
		BSSID: state[1],
	}
}

func (w *boxPlatformInterfaceWrapper) UsePlatformConnectionOwnerFinder() bool {
	return true
}

func (w *boxPlatformInterfaceWrapper) FindConnectionOwner(request *adapter.FindConnectionOwnerRequest) (*adapter.ConnectionOwner, error) {
	var uid int32
	if useProcfs {
		sourceAddr, err := netip.ParseAddr(request.SourceAddress)
		if err != nil {
			return nil, E.Cause(err, "invalid source address")
		}
		source := netip.AddrPortFrom(sourceAddr, uint16(request.SourcePort))
		destAddr, err := netip.ParseAddr(request.DestinationAddress)
		if err != nil {
			return nil, E.Cause(err, "invalid destination address")
		}
		destination := netip.AddrPortFrom(destAddr, uint16(request.DestinationPort))

		var network string
		switch request.IpProtocol {
		case int32(syscall.IPPROTO_TCP):
			network = "tcp"
		case int32(syscall.IPPROTO_UDP):
			network = "udp"
		default:
			return nil, E.New("unknown protocol: ", request.IpProtocol)
		}

		uid = procfs.ResolveSocketByProcSearch(network, source, destination)
	} else {
		var err error
		uid, err = intfBox.FindConnectionOwner(request.IpProtocol, request.SourceAddress, request.SourcePort, request.DestinationAddress, request.DestinationPort)
		if err != nil {
			return nil, err
		}
	}
	// Android answers -1 for an unknown owner too, and the app calls every UID up to 1000 "android".
	if uid < 0 {
		return nil, E.New("connection owner not found")
	}
	owner := &adapter.ConnectionOwner{
		UserId: uid,
	}
	if packageName, err := intfBox.PackageNameByUid(uid); err == nil && packageName != "" {
		owner.AndroidPackageNames = strings.Split(packageName, ",")
	}
	return owner, nil
}

func (w *boxPlatformInterfaceWrapper) UsePlatformNotification() bool {
	return intfBox != nil
}

func (w *boxPlatformInterfaceWrapper) SendNotification(notification *adapter.Notification) error {
	return intfBox.SendNotification(notification.Identifier, notification.TypeID, notification.Title, notification.Body, notification.OpenURL)
}

func (w *boxPlatformInterfaceWrapper) ProcessPlatformOptions(options option.TunPlatformOptions) error {
	return nil
}
func (w *boxPlatformInterfaceWrapper) CancelNotification(identifier string, typeID int32) error {
	return intfBox.CancelNotification(identifier, typeID)
}
func (w *boxPlatformInterfaceWrapper) UsePlatformNeighborResolver() bool { return false }
func (w *boxPlatformInterfaceWrapper) StartNeighborMonitor(listener adapter.NeighborUpdateListener) error {
	return os.ErrInvalid
}
func (w *boxPlatformInterfaceWrapper) CloseNeighborMonitor(listener adapter.NeighborUpdateListener) error {
	return nil
}
func (w *boxPlatformInterfaceWrapper) UsePlatformShell() bool    { return false }
func (w *boxPlatformInterfaceWrapper) CheckPlatformShell() error { return os.ErrPermission }
func (w *boxPlatformInterfaceWrapper) OpenShellSession(user *adapter.PlatformUser, command string, env []string, term string, rows int32, cols int32) (adapter.ShellSession, error) {
	return nil, os.ErrPermission
}
func (w *boxPlatformInterfaceWrapper) LookupUser(username string) (*adapter.PlatformUser, error) {
	return nil, os.ErrInvalid
}
func (w *boxPlatformInterfaceWrapper) LookupSFTPServer() (string, error) { return "", os.ErrInvalid }
func (w *boxPlatformInterfaceWrapper) ReadSystemSSHHostKey() ([]byte, error) {
	return nil, os.ErrPermission
}
func (w *boxPlatformInterfaceWrapper) TailscaleHostname() string { return "" }
func (w *boxPlatformInterfaceWrapper) UsePlatformBridge() bool   { return false }
func (w *boxPlatformInterfaceWrapper) CreateBridge(options adapter.BridgeOptions) (adapter.BridgeSession, error) {
	return nil, os.ErrPermission
}

var _ adapter.PlatformInterface = (*boxPlatformInterfaceWrapper)(nil)

// io.Writer

var disableSingBoxLog = false

func (w *boxPlatformInterfaceWrapper) Write(p []byte) (n int, err error) {
	// use neko_log
	if !disableSingBoxLog {
		log.Print(string(p))
	}
	return len(p), nil
}

// logging

type boxPlatformLogWriterWrapper struct {
	level sblog.Level
}

// platformLogWriter returns the writer that takes a core's log to the app's, or nil with logging off, which
// spares the core formatting every line and running a connection tracker of its own. A core with neither a
// writer nor an API has no Clash mode either, so one whose rules ask for the mode gets a writer all the same.
func platformLogWriter(options option.Options) sblog.PlatformWriter {
	if nekoLogDisable && len(clashmode.CalculateModeList(options)) == 0 {
		return nil
	}
	// No level, or one that box.New refuses, reads as trace.
	level, _ := sblog.ParseLevel(common.PtrValueOrDefault(options.Log).Level)
	return &boxPlatformLogWriterWrapper{level}
}

func (w *boxPlatformLogWriterWrapper) DisableColors() bool { return true }

// WriteMessage gets the lines of every level: the core applies its own only to what it prints itself.
func (w *boxPlatformLogWriterWrapper) WriteMessage(level uint8, message string) {
	if level > w.level {
		return
	}
	if !strings.HasSuffix(message, "\n") {
		message += "\n"
	}
	nekoLogWriter{}.Write([]byte(message))
}
