package xray

import (
	"bytes"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/netip"
	"net/url"
	"slices"
	"strconv"
	"strings"

	M "github.com/sagernet/sing/common/metadata"
	"github.com/xtls/xray-core/infra/conf"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/splithttp"
	xtls "github.com/xtls/xray-core/transport/internet/tls"
	"golang.org/x/net/http/httpguts"
)

var errNativeStream = errors.New("invalid or unsupported Xray stream settings")

// Check the JSON before decoding Xray types: some fields resolve environment
// variables during unmarshal, and several nested settings are raw JSON.
const xhttpFields = `headers xpaddingbytes xpaddingobfsmode xpaddingkey xpaddingheader xpaddingplacement xpaddingmethod
	uplinkhttpmethod sessionidplacement sessionidkey sessionidtable sessionidlength seqplacement seqkey
	uplinkdataplacement uplinkdatakey uplinkchunksize nogrpcheader nosseheader scmaxeachpostbytes
	scminpostsintervalms scmaxbufferedposts scstreamupserversecs servermaxheaderbytes xmux downloadsettings`

var nativeFields = map[string]string{
	"stream":              "network method security tlssettings realitysettings finalmask rawsettings tcpsettings wssettings httpupgradesettings grpcsettings xhttpsettings splithttpsettings",
	"downloadsettings":    "address port network method security tlssettings realitysettings finalmask xhttpsettings splithttpsettings",
	"tlssettings":         "servername fingerprint alpn minversion maxversion allowinsecure pinnedpeercertsha256 verifypeercertbyname",
	"realitysettings":     "servername fingerprint password publickey shortid mldsa65verify spiderx show",
	"rawsettings":         "header acceptproxyprotocol",
	"tcpsettings":         "header acceptproxyprotocol",
	"header":              "type",
	"wssettings":          "host path headers heartbeatperiod acceptproxyprotocol",
	"httpupgradesettings": "host path headers acceptproxyprotocol",
	"grpcsettings":        "authority servicename multimode idle_timeout health_check_timeout permit_without_stream initial_windows_size user_agent",
	"xhttpsettings":       "host path mode extra " + xhttpFields,
	"splithttpsettings":   "host path mode extra " + xhttpFields,
	"extra":               xhttpFields,
	"xmux":                "maxconcurrency maxconnections cmaxreusetimes hmaxrequesttimes hmaxreusablesecs hkeepaliveperiod",
	"finalmask":           "tcp udp",
	"mask":                "type settings",
	"fragment":            "packets length lengths delay delays maxsplit",
	"salamander":          "password packetsize",
	"tcpheader":           "clients servers",
	"udpheader":           "client server mode",
	"packetitem":          "type packet",
}

// Array elements have their own schema; in particular a mask can't contain
// arbitrary nested arrays, or another mask chain.
var nativeArrayItems = map[string]string{
	"alpn": "protocol", "lengths": "length", "delays": "delay",
	"tcp": "mask", "udp": "mask", "clients": "sequence", "servers": "sequence",
	"sequence": "packetitem", "client": "packetitem", "server": "packetitem",
}

// Int32Range parses strings with Atoi before narrowing to int32. Bound the
// original values before Xray allocates padding or enumerates session ID lengths.
var nativeRanges = map[string]struct{ min, max int }{
	"length": {1, 65536}, "maxsplit": {0, maxFragmentSplits},
	"delay":         {0, 1000},
	"xpaddingbytes": {1, 65536}, "sessionidlength": {1, 256},
	"uplinkchunksize": {1, 16 << 20}, "scmaxeachpostbytes": {1, 16 << 20},
	"scminpostsintervalms": {1, 60000}, "scstreamupserversecs": {1, 1<<31 - 1},
	"maxconnections": {0, 64}, "maxconcurrency": {0, 1<<31 - 1},
	"cmaxreusetimes": {0, 1<<31 - 1}, "hmaxrequesttimes": {0, 1<<31 - 1}, "hmaxreusablesecs": {0, 1<<31 - 1},
}

func validNativeFields(dec *json.Decoder, field string, download bool) bool {
	if field == "downloadsettings" {
		if download {
			return false
		}
		download = true
	}
	if field == "settings" {
		// Validate this raw object in validNativeMask once the type is known.
		var raw json.RawMessage
		return dec.Decode(&raw) == nil && len(raw) != 0 && raw[0] == '{'
	}
	token, err := dec.Token()
	if err != nil || token == nil {
		return false
	}
	switch token {
	case json.Delim('{'):
		allowed := strings.Fields(nativeFields[field])
		if len(allowed) == 0 && field != "headers" {
			return false
		}
		seen := make(map[string]bool)
		var packetType, packet string
		for dec.More() {
			keyToken, err := dec.Token()
			key, ok := keyToken.(string)
			if err != nil || !ok || !httpguts.ValidHeaderFieldName(key) {
				return false
			}
			key = strings.ToLower(key)
			if seen[key] {
				return false
			}
			seen[key] = true
			if field == "headers" {
				value, err := dec.Token()
				text, ok := value.(string)
				if err != nil || !ok || !httpguts.ValidHeaderFieldValue(text) {
					return false
				}
				continue
			}
			if !slices.Contains(allowed, key) {
				return false
			}
			switch {
			case field == "packetitem" && key == "type":
				if dec.Decode(&packetType) != nil {
					return false
				}
			case field == "packetitem":
				if dec.Decode(&packet) != nil {
					return false
				}
			case field == "salamander" && key == "password":
				var password string
				if dec.Decode(&password) != nil || len(password) < 4 || len(password) > 128 || !printableMaskText(password) {
					return false
				}
			case field == "udpheader" && key == "mode":
				var mode string
				if dec.Decode(&mode) != nil || mode != "prefix" {
					return false
				}
			default:
				if !validNativeFields(dec, key, download) {
					return false
				}
			}
		}
		if field != "headers" && seen["extra"] {
			for key := range seen {
				if key != "host" && key != "path" && key != "mode" && key != "extra" {
					return false
				}
			}
		}
		switch field {
		case "fragment":
			if seen["lengths"] == seen["length"] || seen["delays"] && seen["delay"] {
				return false
			}
		case "udpheader":
			if !seen["client"] || !seen["server"] {
				return false
			}
		case "packetitem":
			if !validNativeHeaderPacket(packetType, packet) {
				return false
			}
		case "salamander":
			if !seen["password"] {
				return false
			}
		case "tcpheader":
			if len(seen) != len(allowed) {
				return false
			}
		}
		_, err = dec.Token()
		return err == nil
	case json.Delim('['):
		item, ok := nativeArrayItems[field]
		if !ok {
			return false
		}
		limit := 1
		if field == "alpn" || field == "lengths" || field == "delays" {
			limit = 256
		}
		count := 0
		for dec.More() {
			count++
			if count > limit || !validNativeFields(dec, item, download) {
				return false
			}
		}
		_, err = dec.Token()
		return err == nil && (count > 0 || field == "alpn")
	}
	if field == "packetsize" {
		switch v := token.(type) {
		case json.Number:
			size, err := v.Int64()
			return err == nil && size >= 512 && size <= 1400
		case string:
			from, to, err := conf.ParseRangeString(v)
			return err == nil && from >= 512 && to >= from && to <= 1400 && v == strconv.Itoa(from)+"-"+strconv.Itoa(to)
		default:
			return false
		}
	}
	if field == "address" {
		host, ok := token.(string)
		if !ok || strings.HasPrefix(host, "env:") {
			return false
		}
		addr := M.ParseAddr(host)
		return validNativeDomain(host) || addr.IsValid() && addr.Zone() == "" && !addr.Unmap().IsUnspecified()
	}
	if field == "alpn" {
		// Preserve legacy comma lists, but require an explicit array for H3.
		text, ok := token.(string)
		return ok && text != "h3"
	}
	if nativeFields[field] != "" || field == "headers" || nativeArrayItems[field] != "" {
		return false
	}
	if limit, ok := nativeRanges[field]; ok {
		switch value := token.(type) {
		case float64:
			return value >= float64(limit.min) && value <= float64(limit.max)
		case string:
			from, to, err := conf.ParseRangeString(value)
			return err == nil && value != "" && from >= limit.min && to >= from && to <= limit.max
		default:
			return false
		}
	}
	return true
}

func nativeStreamSettings(raw []byte, vision bool) (*internet.MemoryStreamConfig, error) {
	var c conf.StreamConfig
	if len(raw) > 1<<20 || !json.Valid(raw) || !validNativeFields(json.NewDecoder(bytes.NewReader(raw)), "stream", false) || json.Unmarshal(raw, &c) != nil {
		return nil, errNativeStream
	}
	if !normalizeNativeStream(&c, vision, false) {
		return nil, errNativeStream
	}
	config, err := c.Build()
	if err != nil {
		return nil, errNativeStream
	}
	settings, err := nativeMemoryStream(config)
	if err != nil {
		return nil, errNativeStream
	}
	if x, ok := settings.ProtocolSettings.(*splithttp.Config); ok && x.DownloadSettings != nil {
		// XHTTP otherwise initializes this on first dial, without our socket capability.
		down, err := nativeMemoryStream(x.DownloadSettings)
		if err != nil || down.Destination == nil || down.ProtocolName != "xhttp" {
			return nil, errNativeStream
		}
		if _, ok := down.ProtocolSettings.(*splithttp.Config); !ok {
			return nil, errNativeStream
		}
		settings.DownloadSettings = down
	}
	return settings, nil
}

func nativeHTTP3(settings *internet.MemoryStreamConfig) bool {
	t := xtls.ConfigFromStreamSettings(settings)
	return t != nil && settings.ProtocolName == "xhttp" && slices.Equal(t.NextProtocol, []string{"h3"})
}

func normalizeNativeStream(c *conf.StreamConfig, vision, download bool) bool {
	if c.Method != nil {
		if c.Network != nil {
			return false
		}
		c.Network = c.Method
	}
	network := "raw"
	if c.Network != nil {
		network = strings.ToLower(string(*c.Network))
	}
	if download && (c.Address == nil || c.Port == 0 || network != "xhttp" && network != "splithttp") {
		return false
	}
	if c.RAWSettings != nil {
		if c.TCPSettings != nil {
			return false
		}
		c.TCPSettings = c.RAWSettings
	}
	if c.XHTTPSettings != nil {
		if c.SplitHTTPSettings != nil {
			return false
		}
		c.SplitHTTPSettings = c.XHTTPSettings
	}
	// Supply an explicit config even for defaults: no global core transport registry.
	switch network {
	case "raw", "tcp":
		network = "raw"
		if c.TCPSettings == nil {
			c.TCPSettings = new(conf.TCPConfig)
		}
		if c.TCPSettings.AcceptProxyProtocol {
			return false
		}
		if h := c.TCPSettings.HeaderConfig; h != nil {
			var header struct {
				Type string `json:"type"`
			}
			if json.Unmarshal(h, &header) != nil || header.Type != "none" {
				return false
			}
			c.TCPSettings.HeaderConfig = nil
		}
	case "grpc":
		if c.GRPCSettings == nil {
			c.GRPCSettings = new(conf.GRPCConfig)
		}
		g := c.GRPCSettings
		if g.IdleTimeout < 0 || g.HealthCheckTimeout < 0 || g.InitialWindowsSize < 0 || !validNativeHost(g.Authority) || !httpguts.ValidHeaderFieldValue(g.UserAgent) || strings.HasSuffix(g.ServiceName, "/") {
			return false
		}
	case "ws", "websocket":
		network = "websocket"
		if c.WSSettings == nil {
			c.WSSettings = new(conf.WebSocketConfig)
		}
		w := c.WSSettings
		if w.AcceptProxyProtocol || !validNativeUpgrade(w.Host, w.Path, w.Headers, true) {
			return false
		}
	case "httpupgrade":
		if c.HTTPUPGRADESettings == nil {
			c.HTTPUPGRADESettings = new(conf.HttpUpgradeConfig)
		}
		h := c.HTTPUPGRADESettings
		if h.AcceptProxyProtocol || !validNativeUpgrade(h.Host, h.Path, h.Headers, false) {
			return false
		}
	case "xhttp", "splithttp":
		network = "xhttp"
		if c.SplitHTTPSettings == nil {
			c.SplitHTTPSettings = new(conf.SplitHTTPConfig)
		}
		x := c.SplitHTTPSettings
		if !validNativeXHTTP(x) {
			return false
		}
		if download || x.DownloadSettings != nil {
			if x.Mode == "stream-one" || !strings.EqualFold(c.Security, "tls") && !strings.EqualFold(c.Security, "reality") {
				return false
			}
		}
		if x.DownloadSettings != nil && (download || !normalizeNativeStream(x.DownloadSettings, false, true)) {
			return false
		}
	default:
		return false
	}
	if c.TCPSettings != nil && network != "raw" ||
		c.GRPCSettings != nil && network != "grpc" ||
		c.WSSettings != nil && network != "websocket" ||
		c.HTTPUPGRADESettings != nil && network != "httpupgrade" ||
		c.SplitHTTPSettings != nil && network != "xhttp" {
		return false
	}
	if !validNativeSecurity(c, network, vision) {
		return false
	}
	t := c.TLSSettings
	http3 := t != nil && t.ALPN != nil && slices.Equal(*t.ALPN, conf.StringList{"h3"})
	return validNativeMask(c.FinalMask, http3, vision)
}

func validNativeDomain(name string) bool {
	return name != "." && M.IsDomainName(name)
}

func validNativeHost(host string) bool {
	if host == "" {
		return true
	}
	u, err := url.Parse("https://" + host)
	if err != nil || u.Host != host || !httpguts.ValidHostHeader(host) || strings.HasSuffix(host, ":") {
		return false
	}
	if u.Port() != "" {
		if port, err := strconv.ParseUint(u.Port(), 10, 16); err != nil || port == 0 {
			return false
		}
	}
	return validNativeDomain(u.Hostname()) || M.ParseSocksaddrHostPort(u.Hostname(), 0).IsIP()
}

func validNativeUpgrade(host, path string, headers map[string]string, websocket bool) bool {
	for k, v := range headers {
		if strings.EqualFold(k, "host") {
			if !websocket || host != "" {
				return false
			}
			host = v
		}
	}
	u, err := url.Parse(path)
	if err != nil || u.IsAbs() || u.Host != "" || u.Fragment != "" || !validNativeHost(host) {
		return false
	}
	if ed := u.Query().Get("ed"); ed != "" {
		if value, err := strconv.ParseUint(ed, 10, 16); err != nil || value == 0 {
			return false
		}
	}
	return true
}

func validNativeSecurity(c *conf.StreamConfig, network string, vision bool) bool {
	if vision && network != "raw" {
		return false
	}
	switch strings.ToLower(c.Security) {
	case "", "none":
		return !vision && c.TLSSettings == nil && c.REALITYSettings == nil
	case "tls":
		if c.REALITYSettings != nil {
			return false
		}
		t := c.TLSSettings
		if t == nil {
			return true
		}
		if t.AllowInsecure || t.ServerName != "" && !validNativeCertName(t.ServerName) {
			return false
		}
		fp := strings.ToLower(t.Fingerprint)
		if fp != "" && xtls.PresetFingerprints[fp] == nil && xtls.ModernFingerprints[fp] == nil {
			return false
		}
		// Xray's uTLS adapter does not copy version bounds. Only raw exposes
		// the negotiated version to the caller for enforcement.
		if (t.MinVersion != "" || t.MaxVersion != "") && network != "raw" {
			return false
		}
		for _, v := range []string{t.MinVersion, t.MaxVersion} {
			if v != "" && v != "1.3" && (vision || v != "1.2") {
				return false
			}
		}
		if t.MinVersion == "1.3" && t.MaxVersion == "1.2" {
			return false
		}
		if t.ALPN != nil && len(*t.ALPN) > 0 {
			h1 := slices.Equal(*t.ALPN, conf.StringList{"http/1.1"})
			both := slices.Equal(*t.ALPN, conf.StringList{"h2", "http/1.1"})
			// With uTLS the XHTTP dialer can negotiate HTTP/1.1 even for h2-only ALPN.
			if network == "xhttp" {
				if !both && (fp != "" || !slices.Equal(*t.ALPN, conf.StringList{"h3"})) {
					return false
				}
			} else if network == "websocket" || network == "httpupgrade" {
				if !h1 {
					return false
				}
			} else if !both && !(h1 && network == "raw") && !slices.Equal(*t.ALPN, conf.StringList{"h2"}) {
				return false
			}
		}
		if t.PinnedPeerCertSha256 != "" {
			for hash := range strings.SplitSeq(t.PinnedPeerCertSha256, ",") {
				if strings.TrimSpace(hash) == "" {
					return false
				}
			}
		}
		if t.VerifyPeerCertByName != "" {
			for name := range strings.SplitSeq(t.VerifyPeerCertByName, ",") {
				if !validNativeCertName(strings.TrimSpace(name)) {
					return false
				}
			}
		}
		return true
	case "reality":
		r := c.REALITYSettings
		if c.TLSSettings != nil || r == nil || r.Show || !validNativeDomain(r.ServerName) || r.Password != "" && r.PublicKey != "" {
			return false
		}
		key := r.PublicKey
		if r.Password != "" {
			key = r.Password
		}
		if len(key) != base64.RawURLEncoding.EncodedLen(32) {
			return false
		}
		if decoded, err := base64.RawURLEncoding.Strict().DecodeString(key); err != nil || len(decoded) != 32 {
			return false
		}
		if r.SpiderX != "" {
			u, err := url.Parse(r.SpiderX)
			if err != nil || strings.HasPrefix(r.SpiderX, "//") || u.Host != "" || u.RawQuery != "" || u.Fragment != "" {
				return false
			}
		}
		switch fp := strings.ToLower(r.Fingerprint); fp {
		case "", "chrome", "firefox", "safari", "random":
			return true
		default:
			return xtls.ModernFingerprints[fp] != nil
		}
	default:
		return false
	}
}

func validNativeCertName(name string) bool {
	_, err := netip.ParseAddr(name)
	return !xtls.IsFromMitm(name) && (validNativeDomain(name) || err == nil)
}

func validNativeXHTTP(x *conf.SplitHTTPConfig) bool {
	if x.Extra != nil {
		var extra conf.SplitHTTPConfig
		if json.Unmarshal(x.Extra, &extra) != nil {
			return false
		}
		extra.Host, extra.Path, extra.Mode = x.Host, x.Path, x.Mode
		*x = extra
	}
	path, _, _ := strings.Cut(x.Path, "?")
	if !validNativeHost(x.Host) || !httpguts.ValidHeaderFieldValue(x.Path) || strings.Contains(path, "://") || x.ScMaxBufferedPosts < 0 || x.ScMaxBufferedPosts > 1<<31-1 || x.ServerMaxHeaderBytes < 0 {
		return false
	}
	for _, key := range []string{x.XPaddingHeader, x.XPaddingKey, x.UplinkHTTPMethod, x.SessionIDKey, x.SeqKey, x.UplinkDataKey} {
		if len(key) > 128 || key != "" && !httpguts.ValidHeaderFieldName(key) {
			return false
		}
	}
	// Xray retires usage-limited clients before reserving in-flight streams.
	if x.Xmux.CMaxReuseTimes.To > 0 {
		return false
	}
	if x.UplinkDataPlacement == "header" || x.UplinkDataPlacement == "cookie" {
		// Cap the encoded data at 64 KiB and at most 128 copies of the key.
		if x.ScMaxEachPostBytes.To == 0 {
			x.ScMaxEachPostBytes = conf.Int32Range{From: 6144, To: 6144}
		}
		chunk := max(int(x.UplinkChunkSize.From), 64)
		if x.UplinkChunkSize.To == 0 {
			chunk = 2048
		}
		size := int(x.ScMaxEachPostBytes.To)
		if size > 48<<10 || base64.RawURLEncoding.EncodedLen(size) > 128*min(chunk, 65536) {
			return false
		}
	}
	return (x.SessionIDTable == "") == (x.SessionIDLength.To == 0) && len(x.SessionIDTable) <= 256 &&
		strings.IndexFunc(x.SessionIDTable, func(r rune) bool { return r < '!' || r > '~' }) < 0 &&
		x.Xmux.HKeepAlivePeriod >= -1 && x.Xmux.HKeepAlivePeriod <= 1<<31-1
}

func printableMaskText(value string) bool {
	return strings.IndexFunc(value, func(r rune) bool { return r < ' ' || r > '~' }) < 0
}

func validNativeHeaderPacket(kind, packet string) bool {
	if len(packet) == 0 || len(packet) > hex.EncodedLen(64) {
		return false
	}
	switch kind {
	case "str":
		return len(packet) <= 64 && printableMaskText(packet)
	case "hex":
		_, err := hex.DecodeString(packet)
		return err == nil
	case "base64":
		data, err := base64.StdEncoding.DecodeString(packet)
		return err == nil && len(data) <= 64 && base64.StdEncoding.EncodeToString(data) == packet
	default:
		return false
	}
}

func validNativeMask(mask *conf.FinalMask, http3, vision bool) bool {
	if mask == nil {
		return true
	}
	if len(mask.Tcp)+len(mask.Udp) != 1 || http3 != (len(mask.Udp) == 1) {
		return false
	}
	chain := mask.Tcp
	if http3 {
		chain = mask.Udp
	}
	m := chain[0]
	if m.Settings == nil {
		return false
	}
	dec := json.NewDecoder(bytes.NewReader(*m.Settings))
	switch {
	case http3 && m.Type == "salamander":
		dec.UseNumber()
		return validNativeFields(dec, "salamander", false)
	case http3 && m.Type == "header-custom":
		return validNativeFields(dec, "udpheader", false)
	case !http3 && !vision && m.Type == "header-custom":
		return validNativeFields(dec, "tcpheader", false)
	case !http3 && m.Type == "fragment":
		return validNativeFields(dec, "fragment", false) && validNativeFragment(*m.Settings)
	default:
		return false
	}
}

func validNativeFragment(raw json.RawMessage) bool {
	var f conf.FragmentMask
	if json.Unmarshal(raw, &f) != nil || f.MaxSplit.From == 0 && f.MaxSplit.To != 0 {
		return false
	}
	if f.Packets != "" && !strings.EqualFold(f.Packets, "tlshello") {
		from, to, err := conf.ParseRangeString(f.Packets)
		if err != nil || from <= 0 || to < from {
			return false
		}
	}
	return true
}
