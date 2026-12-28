// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted from throneproj/sing-box@2cfd02932e41, option/warp_masque.go and protocol/warpmasque.
// Copyright (C) 2022 by nekohasekai <contact-sagernet@sekai.icu>

package warpmasque

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"math"
	"math/big"
	"net/netip"
	"strings"
	"time"

	boxTLS "github.com/sagernet/sing-box/common/tls"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/json/badoption"
	M "github.com/sagernet/sing/common/metadata"
)

type Options struct {
	System                 bool                             `json:"system,omitempty"`
	MTU                    uint32                           `json:"mtu,omitempty"`
	Address                badoption.Listable[netip.Prefix] `json:"address"`
	PrivateKey             string                           `json:"private_key"`
	PeerPublicKey          string                           `json:"peer_public_key,omitempty"`
	HTTPVersion            int                              `json:"http_version,omitempty" enum:"0,2,3"`
	DisableVersionFallback bool                             `json:"disable_version_fallback,omitempty"`
	option.ServerOptions
	option.OutboundTLSOptionsContainer
	option.QUICOptions
	option.DialerOptions
}

func (o *Options) validate() error {
	if o.System {
		return E.New("masque supports only system:false")
	}
	if o.Detour != "" {
		return E.New("masque does not support detour")
	}
	if o.BindInterface != "" || o.Inet4BindAddress != nil || o.Inet6BindAddress != nil || o.NetNs != "" || o.ProtectPath != "" {
		return E.New("masque requires the platform socket binding and protection")
	}
	if !validHost(o.Server) {
		return E.New("missing or invalid server")
	}
	if o.DomainResolver != nil && o.DomainResolver.Server == "" {
		return E.New("empty domain_resolver")
	}
	if o.ServerPort == 0 {
		o.ServerPort = 443
	}
	if o.HTTPVersion != 0 && o.HTTPVersion != 2 && o.HTTPVersion != 3 {
		return E.New("invalid http_version")
	}
	if o.MTU == 0 {
		o.MTU = 1280
	}
	if len(o.Address) == 0 {
		return E.New("missing address")
	}
	for _, prefix := range o.Address {
		if !prefix.IsValid() || !prefix.Addr().IsGlobalUnicast() || prefix.Addr().Is4In6() {
			return E.New("invalid tunnel address")
		}
		if o.MTU < 576 || o.MTU > math.MaxUint16 || prefix.Addr().Is6() && o.MTU < 1280 {
			return E.New("invalid mtu for tunnel address")
		}
	}
	if o.HTTPVersion != 2 {
		// quic-go caps packets at 1452 bytes. Allow 46 bytes for the short header,
		// AEAD tag, DATAGRAM frame, quarter stream ID and context ID.
		const overhead = 46
		if o.InitialPacketSize == 0 {
			o.InitialPacketSize = max(1200, int(o.MTU)+overhead)
		}
		if o.InitialPacketSize < 1200 || o.InitialPacketSize > 1452 || int(o.MTU)+overhead > 1452 ||
			o.DisablePathMTUDiscovery && o.InitialPacketSize < int(o.MTU)+overhead {
			return E.New("incompatible HTTP/3 mtu and initial_packet_size")
		}
	}
	if o.StreamReceiveWindow.Value() > math.MaxInt32 || o.ConnectionReceiveWindow.Value() > math.MaxInt32 || o.MaxConcurrentStreams < 0 || o.IdleTimeout < 0 || o.KeepAlivePeriod < 0 {
		return E.New("invalid transport limits")
	}
	if o.KeepAlivePeriod == 0 {
		o.KeepAlivePeriod = badoption.Duration(30 * time.Second)
	}
	return nil
}

func validHost(host string) bool {
	addr := M.ParseSocksaddrHostPort(host, 0).Unwrap()
	if addr.IsIP() {
		return addr.Addr.Zone() == "" && !addr.Addr.IsUnspecified() && !addr.Addr.IsMulticast()
	}
	return host != "." && M.IsDomainName(host)
}

func (o Options) clientTLS(ctx context.Context, logger log.ContextLogger) (boxTLS.Config, error) {
	if o.TLS == nil || !o.TLS.Enabled {
		return nil, C.ErrTLSRequired
	}
	opt := *o.TLS
	if opt.Insecure {
		return nil, E.New("masque requires peer verification")
	}
	if opt.ServerName != "" && !validHost(opt.ServerName) {
		return nil, E.New("invalid tls.server_name")
	}
	if opt.CertificatePath != "" || opt.ClientCertificatePath != "" || opt.ClientKeyPath != "" || opt.ECH != nil && opt.ECH.ConfigPath != "" {
		return nil, E.New("masque does not support file-backed TLS options")
	}
	if opt.Certificate != nil && strings.TrimSpace(strings.Join(opt.Certificate, "\n")) == "" {
		return nil, E.New("empty masque certificate authority")
	}
	if opt.Engine != "" && opt.Engine != C.TLSEngineGo || opt.Reality != nil && opt.Reality.Enabled ||
		opt.UTLS != nil && opt.UTLS.Enabled || opt.ECH != nil && opt.ECH.Enabled || opt.Spoof != "" {
		return nil, E.New("masque requires standard Go TLS")
	}
	if len(opt.ClientCertificate) != 0 || len(opt.ClientKey) != 0 {
		return nil, E.New("masque derives the client certificate from private_key")
	}
	if o.PeerPublicKey != "" {
		if len(opt.CertificatePublicKeySHA256) != 0 {
			return nil, E.New("peer_public_key conflicts with tls.certificate_public_key_sha256")
		}
		der, err := base64.StdEncoding.DecodeString(o.PeerPublicKey)
		if err != nil {
			return nil, E.New("invalid base64 peer_public_key")
		}
		pub, err := x509.ParsePKIXPublicKey(der)
		if err != nil {
			return nil, E.New("invalid peer_public_key: expected PKIX DER")
		}
		der, err = x509.MarshalPKIXPublicKey(pub)
		if err != nil {
			return nil, E.New("unsupported peer_public_key")
		}
		pin := sha256.Sum256(der)
		opt.CertificatePublicKeySHA256 = [][]byte{pin[:]}
	}
	key, err := parsePrivateKey(o.PrivateKey)
	if err != nil {
		return nil, err
	}
	config, err := boxTLS.NewSTDClient(ctx, logger, o.ServerOptions.Build().Unwrap().AddrString(), opt)
	if err != nil {
		// sing-box includes the supplied PEM in certificate parsing errors.
		return nil, E.New("invalid masque TLS configuration")
	}
	std, err := config.STDConfig()
	if err != nil {
		return nil, err
	}
	now := std.Time
	if now == nil {
		now = time.Now
	}
	// Refresh the short-lived WARP certificate on every handshake, including reconnects.
	std.GetClientCertificate = func(*tls.CertificateRequestInfo) (*tls.Certificate, error) {
		t := now()
		template := &x509.Certificate{
			SerialNumber: big.NewInt(1), SignatureAlgorithm: x509.ECDSAWithSHA256,
			NotBefore: t.Add(-time.Minute), NotAfter: t.Add(24 * time.Hour),
		}
		der, err := x509.CreateCertificate(rand.Reader, template, template, &key.PublicKey, key)
		if err != nil {
			return nil, err
		}
		return &tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}, nil
	}
	return config, nil
}

func parsePrivateKey(content string) (*ecdsa.PrivateKey, error) {
	der, err := base64.StdEncoding.DecodeString(content)
	if err != nil {
		return nil, E.New("invalid base64 private_key")
	}
	key, err := x509.ParseECPrivateKey(der)
	if err != nil {
		parsed, err := x509.ParsePKCS8PrivateKey(der)
		if err != nil {
			return nil, E.New("invalid private_key: expected SEC1 or PKCS#8 DER")
		}
		key, _ = parsed.(*ecdsa.PrivateKey)
	}
	if key == nil || key.Curve != elliptic.P256() {
		return nil, E.New("private_key must be an ECDSA P-256 key")
	}
	return key, nil
}
