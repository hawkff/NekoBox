package xray

import (
	"encoding/base64"
	"encoding/json"
	"strings"
	"testing"

	"github.com/xtls/xray-core/infra/conf"
	"github.com/xtls/xray-core/transport/internet/reality"
	"github.com/xtls/xray-core/transport/internet/splithttp"
	xtls "github.com/xtls/xray-core/transport/internet/tls"
)

func TestNativeXHTTPSplitSettings(t *testing.T) {
	const h3 = `"security":"tls","tlsSettings":{"serverName":"h3.example","alpn":["h3"],"verifyPeerCertByName":"peer.example"},"finalmask":{"udp":[{"type":"salamander","settings":{"password":"example"}}]}`
	const tcp = `"security":"reality","realitySettings":{"serverName":"cdn.example","publicKey":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"},"finalMask":{"tcp":[{"type":"fragment","settings":{"lengths":[2,"4-8"],"delays":[1]}}]}`
	for _, uploadH3 := range []bool{false, true} {
		up, down := tcp, h3
		if uploadH3 {
			up, down = down, up
		}
		download := `"downloadSettings":{"address":"down.example","port":65535,"method":"splithttp",` + down + `,"splithttpSettings":{"path":"/down","extra":{"xmux":{"maxConnections":2}}}}`
		if uploadH3 {
			download = `"extra":{` + download + `}`
		}
		raw := `{"network":"xhttp",` + up + `,"xhttpSettings":{"path":"/up",` + download + `}}`
		s, err := nativeStreamSettings([]byte(raw), false)
		if err != nil {
			t.Fatal(err)
		}
		x := s.ProtocolSettings.(*splithttp.Config)
		d := s.DownloadSettings
		if x.Path != "/up" || x.DownloadSettings == nil || d == nil || d.Destination == nil || d.ProtocolName != "xhttp" || d.DownloadSettings != nil || d.Destination.Address.String() != "down.example" || d.Destination.Port != 65535 {
			t.Fatal("missing split destination or transport")
		}
		if y := d.ProtocolSettings.(*splithttp.Config); y.Path != "/down" || y.Xmux.MaxConnections.To != 2 || !s.HasMasks() || !d.HasMasks() {
			t.Fatal("lost per-leg settings")
		}
		if nativeHTTP3(s) != uploadH3 || nativeHTTP3(d) == uploadH3 {
			t.Fatal("wrong HTTP version for split leg")
		}
		if !uploadH3 {
			s, d = d, s
		}
		if tls := xtls.ConfigFromStreamSettings(s); tls.ServerName != "h3.example" || len(tls.VerifyPeerCertByName) != 1 || tls.VerifyPeerCertByName[0] != "peer.example" || tls.Fingerprint != "" {
			t.Fatal("changed H3 verification settings")
		}
		if r := d.SecuritySettings.(*reality.Config); r.ServerName != "cdn.example" || len(r.PublicKey) != 32 {
			t.Fatal("lost REALITY settings")
		}
	}
}

func rejectNativeStream(t *testing.T, raw string, vision bool) {
	t.Helper()
	if !json.Valid([]byte(raw)) {
		t.Fatal("malformed rejection fixture")
	}
	if settings, err := nativeStreamSettings([]byte(raw), vision); err != errNativeStream || settings != nil {
		t.Fatalf("expected sanitized rejection, got %v", err)
	}
}

func TestNativeXHTTPRejectsUnsafeSplit(t *testing.T) {
	const download = `"network":"xhttp","address":"down.example","port":443,"security":"tls"`
	const prefix = `{"network":"xhttp","security":"tls","xhttpSettings":{"extra":{"downloadSettings":{`
	const suffix = `}}}}`
	valid := prefix + download + suffix
	s, err := nativeStreamSettings([]byte(valid), false)
	if err != nil || s.DownloadSettings == nil || s.DownloadSettings.ProtocolSettings == nil || nativeHTTP3(s.DownloadSettings) {
		t.Fatal("default download settings not initialized")
	}
	t.Setenv("ADDRESS", "down.example")
	for _, address := range []string{``, `.`, `[`, `[]`, `0.0.0.0`, `::`, `fe80::1%wlan0`, `::ffff:0.0.0.0`, `down.example:443`, `env:ADDRESS`, `\u0065nv:ADDRESS`, `https://down.example`, ` leading.space`} {
		rejectNativeStream(t, strings.Replace(valid, "down.example", address, 1), false)
	}
	for _, field := range []string{
		`"Address":"env:SECRET"`, `"pOrt":8443`, `"method":"xhttp"`, `"rawSettings":{}`, `"sockopt":{}`, `"detour":"direct"`, `"dns":{}`,
		`"tlsSettings":{"alpn":["h3"],"fingerprint":"chrome"}`, `"tlsSettings":{"allowInsecure":true}`, `"tlsSettings":{"masterKeyLog":"file"}`,
		`"tlsSettings":{"serverName":"ok.example","SERVERNAME":"bad.example"}`, `"tlsSettings":{"verifyPeerCertByName":"fromMitm"}`,
		`"xhttpSettings":{"path":"https://other.example/"}`, `"xhttpSettings":{"scMaxBufferedPosts":2147483648}`,
		`"xhttpSettings":{"mode":"stream-one"}`, `"xhttpSettings":{"xmux":{"maxConnections":65}}`, `"xhttpSettings":{"extra":{"sessionIDLength":"4294967297","sessionIDTable":"hex"}}`,
		`"xhttpSettings":{"downloadSettings":{` + download + `}}`, `"xhttpSettings":{"extra":{"DOWNLOADSETTINGS":{` + download + `}}}`,
		`"xhttpSettings":{},"splitHTTPSettings":{}`, `"finalmask":{"udp":[{"type":"salamander","settings":{"password":"p"}}]}`,
	} {
		rejectNativeStream(t, prefix+download+`,`+field+suffix, false)
	}
	for _, down := range []string{
		`"network":"xhttp","port":443,"security":"tls"`, `"network":"xhttp","address":"down.example","security":"tls"`,
		`"address":"down.example","port":443,"security":"tls"`, `"network":"raw","address":"down.example","port":443,"security":"tls"`,
		`"network":"xhttp","address":"down.example","port":443,"security":"none"`,
		`"network":"xhttp","address":"down.example","port":443,"security":"reality","realitySettings":{"serverName":"cdn.example","publicKey":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8","spiderX":"/%"}`,
	} {
		rejectNativeStream(t, prefix+down+suffix, false)
	}
	for _, port := range []string{"0", "-1", "65536", "null", `"443"`} {
		rejectNativeStream(t, strings.Replace(valid, "443", port, 1), false)
	}
	rejectNativeStream(t, strings.Replace(valid, `"tls"`, `"none"`, 1), false)
	rejectNativeStream(t, strings.Replace(valid, `"extra"`, `"mode":"stream-one","extra"`, 1), false)
	rejectNativeStream(t, prefix+strings.Repeat(prefix[1:], 999)+download+strings.Repeat(suffix[1:], 999)+suffix, false)
}

func TestNativeXHTTPUploadBounds(t *testing.T) {
	const prefix = `{"network":"xhttp","xhttpSettings":{"mode":"packet-up","uplinkDataPlacement":"cookie",`
	const suffix = `}}`
	settings, err := nativeStreamSettings([]byte(prefix+`"uplinkChunkSize":64`+suffix), false)
	if err != nil || settings.ProtocolSettings.(*splithttp.Config).ScMaxEachPostBytes.To != 6144 {
		t.Fatal("cookie upload has no bounded default")
	}
	for _, fields := range []string{
		`"uplinkDataKey":"` + strings.Repeat("x", 129) + `"`,
		`"uplinkChunkSize":64,"scMaxEachPostBytes":8192`,
		`"scMaxEachPostBytes":"32-65536"`,
		`"xmux":{"cMaxReuseTimes":1}`,
	} {
		rejectNativeStream(t, prefix+fields+suffix, false)
	}
}

func TestNativeFinalMaskBounds(t *testing.T) {
	const h3 = `{"network":"xhttp","security":"tls","tlsSettings":{"alpn":["h3"]}`
	const tcp = `{"security":"tls"`
	const packet = `{"type":"str","packet":"hello"}`
	const tcpMask = `"tcp":[{"type":"header-custom","settings":{"clients":[[` + packet + `]],"servers":[[` + packet + `]]}}]`
	const udpMask = `"udp":[{"type":"header-custom","settings":{"client":[` + packet + `],"server":[` + packet + `]}}]`
	const salamander = `"udp":[{"settings":{"password":"hello"},"type":"salamander"}]`
	masked := func(stream, mask string) string { return stream + `,"finalmask":{` + mask + `}}` }
	for _, item := range []string{
		`{"packet":"00fF","type":"hex"}`, `{"type":"base64","packet":"/w=="}`,
		`{"type":"hex","packet":"` + strings.Repeat("aA", 64) + `"}`,
		`{"type":"base64","packet":"` + base64.StdEncoding.EncodeToString(make([]byte, 64)) + `"}`,
	} {
		for _, raw := range []string{masked(tcp, tcpMask), masked(h3, udpMask)} {
			s, err := nativeStreamSettings([]byte(strings.Replace(raw, packet, item, 1)), false)
			if err != nil || !s.HasMasks() {
				t.Fatal("valid encoded header rejected")
			}
		}
	}
	for _, raw := range []string{
		masked(tcp, strings.Replace(tcpMask, "hello", strings.Repeat("~", 64), 1)), masked(h3, udpMask),
		masked(h3, strings.Replace(udpMask, `"client"`, `"mode":"prefix","client"`, 1)),
		masked(h3, strings.Replace(salamander, "hello", strings.Repeat("x ", 64), 1)),
	} {
		if s, err := nativeStreamSettings([]byte(raw), false); err != nil || !s.HasMasks() {
			t.Fatal("valid bounded mask rejected")
		}
	}
	rejectNativeStream(t, masked(tcp, tcpMask), true)
	for _, raw := range []string{
		masked(tcp, udpMask), masked(h3, tcpMask), masked(h3, tcpMask+`,`+udpMask), masked(h3, udpMask+`,"quicParams":{}`),
		masked(h3, `"udp":[{"type":"turn","settings":{}}]`), masked(h3, `"udp":[null]`), masked(h3, `"udp":[{}]`),
		masked(h3, strings.Replace(salamander, "hello", "abc", 1)),
		masked(h3, strings.Replace(salamander, "hello", strings.Repeat("x", 129), 1)),
		masked(h3, strings.Replace(salamander, `"password"`, `"password":"a","PASSWORD"`, 1)),
		masked(h3, strings.Replace(salamander, `"password"`, `"packetSize":0,"password"`, 1)),
		masked(tcp, strings.Replace(tcpMask, `[[`+packet+`]]`, `[`+packet+`]`, 1)),
		masked(tcp, strings.Replace(tcpMask, packet, packet+`,`+packet, 1)),
		masked(tcp, strings.Replace(tcpMask, `"servers"`, `"errors"`, 1)),
		masked(h3, strings.Replace(udpMask, `"client"`, `"mode":"standalone","client"`, 1)),
		masked(h3, strings.Replace(udpMask, `"client"`, `"mode":"","client"`, 1)),
		masked(h3, strings.Replace(udpMask, `"server"`, `"CLIENT"`, 1)),
		strings.Replace(h3, `"xhttp"`, `"raw"`, 1) + `}`, strings.Replace(h3, `"tls"`, `"none"`, 1) + `}`,
		strings.Replace(h3, `["h3"]`, `"h3"`, 1) + `}`, strings.Replace(h3, `["h3"]`, `["h3"],"fingerprint":"chrome"`, 1) + `}`,
		strings.Replace(h3, `["h3"]`, strings.Repeat("[", 4096)+`"h3"`+strings.Repeat("]", 4096), 1) + `}`,
	} {
		rejectNativeStream(t, raw, false)
	}
	for _, item := range []string{
		`{}`, `{"type":"str"}`, `{"packet":"abc"}`, `{"type":"str","packet":[1]}`, `{"type":"array","packet":"AA=="}`,
		`{"type":"hex","packet":""}`, `{"type":"hex","packet":"fff"}`, `{"type":"hex","packet":"0x12"}`,
		`{"type":"hex","packet":"` + strings.Repeat("00", 65) + `"}`, `{"type":"hex","packet":"ff","TYPE":"hex"}`,
		`{"type":"base64","packet":""}`, `{"type":"base64","packet":"_w=="}`, `{"type":"base64","packet":"/w"}`,
		`{"type":"base64","packet":"/x=="}`, `{"type":"base64","packet":"/w==\r\n"}`,
		`{"type":"base64","packet":"` + base64.StdEncoding.EncodeToString(make([]byte, 65)) + `"}`,
		`{"type":"hex","packet":"ff","capture":"x"}`, `{"type":"base64","packet":"AA==","rand":1}`,
		`{"type":"str","packet":"a","transform":{}}`, `{"type":"str","packet":"a","delay":0}`, `{"type":"str","packet":"a","Packet":"b"}`,
	} {
		rejectNativeStream(t, masked(tcp, strings.Replace(tcpMask, packet, item, 1)), false)
		rejectNativeStream(t, masked(h3, strings.Replace(udpMask, packet, item, 1)), false)
	}
	for _, text := range []string{"", `\n`, `\u007f`, `é`, strings.Repeat("z", 65)} {
		rejectNativeStream(t, masked(tcp, strings.Replace(tcpMask, "hello", text, 1)), false)
		rejectNativeStream(t, masked(h3, strings.Replace(udpMask, "hello", text, 1)), false)
	}
}

func TestNativeGeckoPacketSize(t *testing.T) {
	const prefix = `{"network":"xhttp","security":"tls","tlsSettings":{"alpn":["h3"]},"finalmask":{"udp":[{"type":"salamander","settings":{"password":"hello","packetSize":`
	const suffix = `}}]}}`
	for _, size := range []string{`512`, `1400`, `"512-1400"`, `"1200-1200"`} {
		settings, err := nativeStreamSettings([]byte(prefix+size+suffix), false)
		if err != nil || !settings.HasMasks() {
			t.Fatal("valid Gecko packet size rejected")
		}
	}
	for _, size := range []string{
		`511`, `1401`, `512.0`, `6e2`, `true`, `null`, `[]`, `{}`, `""`, `"512"`, `"512-"`, `"512-513-514"`,
		`"511-1400"`, `"512-1401"`, `"900-512"`, `"0512-1400"`, `"+512-1400"`, `"512-+1400"`, `"512-1400 "`,
		`"4294967808-4294968696"`, `512,"PACKETSIZE":512`, `512,"password":"hello"`, `512,"unknown":0`,
	} {
		rejectNativeStream(t, prefix+size+suffix, false)
	}
	rejectNativeStream(t, strings.Replace(prefix, `"password":"hello",`, "", 1)+`512`+suffix, false)
}

func TestNativeFragmentBounds(t *testing.T) {
	const prefix = `{"finalmask":{"tcp":[{"type":"fragment","settings":{`
	const suffix = `}}]}}`
	for _, fields := range []string{
		`"packets":"tlshello","length":"100-200","delay":"10-20"`,
		`"packets":"1-3","length":1,"maxSplit":4096`, `"length":65536,"maxSplit":0`,
		`"lengths":[1,"2-3"],"delays":[0,"1-1000"],"maxSplit":"2-6"`,
	} {
		if s, err := nativeStreamSettings([]byte(prefix+fields+suffix), false); err != nil || !s.HasMasks() {
			t.Fatal("valid fragmentation settings rejected")
		}
	}
	for _, fields := range []string{
		`"length":1,"maxSplit":4097`, `"length":1,"maxSplit":"0-10"`, `"length":1,"maxSplit":"4294967297"`,
		`"length":1,"delay":1000,"maxSplit":6`, `"length":1,"delays":[0,"0-1000"],"maxSplit":"1-7"`,
		`"length":0`, `"length":"1-65537"`, `"lengths":[0,1]`, `"lengths":[2,"4294967297"]`,
		`"length":1,"LENGTH":1`, `"length":1,"lengths":[1]`, `"length":1,"delay":0,"delays":[0]`,
		`"lengths":[` + strings.Repeat(`1,`, 256) + `1]`, `"length":1,"delays":[` + strings.Repeat(`0,`, 256) + `0]`,
	} {
		rejectNativeStream(t, prefix+fields+suffix, false)
	}
}

func TestNativeMaskRejectsExecutableSettingsBeforeBuild(t *testing.T) {
	const h3 = `"network":"xhttp","security":"tls","tlsSettings":{"alpn":["h3"]},"finalmask":{"udp":[`
	for _, mask := range []string{
		`{"type":"noise","settings":{"script":"return 1"}}`, `{"type":"noise","settings":{"noise":[{"rand":1}]}}`,
		`{"type":"salamander","settings":{"password":"hello","packetSize":1200,"script":"return 1"}}`,
		`{"type":"header-custom","settings":{"client":[{"type":"hex","packet":"00","transform":{"script":"return 1"}}],"server":[{"type":"str","packet":"test"}]}}`,
	} {
		leg := h3 + mask + `]}`
		for _, raw := range []string{
			`{` + leg + `}`,
			`{"network":"xhttp","security":"tls","xhttpSettings":{"extra":{"downloadSettings":{"address":"down.example","port":443,` + leg + `}}}}`,
		} {
			var stream conf.StreamConfig
			peerCheck(t, json.Unmarshal([]byte(raw), &stream))
			if normalizeNativeStream(&stream, false, false) {
				t.Fatal("executable mask reached the build stage")
			}
		}
	}
}
