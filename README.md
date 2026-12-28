<div align="center">

# NekoBox for Android

![Android 7.0+](https://img.shields.io/badge/Android-7.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white)
[![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-0A7BBB?style=flat-square)](LICENSE)
[![Add to Obtainium][obtainium-badge]][obtainium]

</div>

[obtainium-badge]:
  https://img.shields.io/badge/Add_to-Obtainium-6750A4?style=flat-square
[obtainium]:
  https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fadd%2Fhttps%3A%2F%2Fgithub.com%2Fhawkff%2FNekoBox

## Contents

- [Disclaimer](#disclaimer)
- [Download](#download)
- [Protocols](#protocols)
  - [Proxy engine](#proxy-engine)
  - [Tailscale](#tailscale)
  - [Nebula](#nebula)
  - [Tailcat](#tailcat)
- [Subscriptions](#subscriptions)
  - [Provider metadata](#provider-metadata)
- [DNS filtering](#dns-filtering)
- [Routing](#routing)
  - [Routing profiles](#routing-profiles)
- [Leak protection](#leak-protection)
- [Automation, sharing and diagnostics](#automation-sharing-and-diagnostics)
- [Home screen](#home-screen)
- [Local API](#local-api)
- [Usage and crash reporting](#usage-and-crash-reporting)
- [License](#license)

## Disclaimer

This project's sole purpose is technical research. It does not provide any network proxy service. Do not use it for anything that breaks local laws or regulations. You bear all risk that comes from using it. The author may change, update or remove any part of this project or its contents at any time without notice.

## Download

Get the APK for your device's processor from the [Releases page](https://github.com/hawkff/NekoBox/releases).

Do not install NekoBox from Google Play. A third party has controlled that listing since May 2024, and its builds are closed source.

Once installed, the app checks GitHub for a newer release once a day, through the proxy when one is connected. When it finds one, a notification and a banner on Home offer to update. Update downloads the APK for your processor, checks it against the SHA-256 published with the release and against this app's signing key, and installs it. Android asks the first time whether NekoBox may install apps. To stop the daily check, turn off Check for updates automatically under Settings > Advanced.

## Protocols

| Group | Protocols |
| --- | --- |
| Standard | SOCKS 4, 4a and 5, HTTP, HTTPS, SSH |
| Shadowsocks and V2Ray | Shadowsocks, ShadowsocksR, VMess, VLESS, Trojan |
| TLS and multiplexing | AnyTLS, ShadowTLS, Snell 1 to 5 |
| QUIC | Hysteria 2, TUIC 5, Juicity |
| WireGuard | WireGuard, AmneziaWG, Tailscale |
| Your own computer | Tailcat, for the apps you pick |
| Bundled clients | NaïveProxy, Mieru |
| VPN clients | OpenVPN, OpenConnect, IKEv2 and SSTP |
| HTTP tunnels | TrustTunnel, MASQUE CONNECT-IP and WARP MASQUE |
| Custom | sing-box configs, outbounds and endpoints, or an Xray outbound |

The profile editors offer these transport and security options:

| Protocol | V2Ray transports | Reality | ECH | Obfuscation |
| --- | :---: | :---: | :---: | :---: |
| VMess | ✅ | ✅ | ✅ | ❌ |
| VLESS | ✅ | ✅ | ✅ | ❌ |
| Trojan | ✅ | ✅ | ✅ | ❌ |
| AnyTLS | ❌ | ✅ | ✅ | ❌ |
| Hysteria 2 | ❌ | ❌ | ✅ | ✅ |
| TUIC 5 | ❌ | ❌ | ✅ | ❌ |
| Juicity | ❌ | ❌ | ❌ | ❌ |

The V2Ray transports are TCP, mKCP, WebSocket, HTTP/2, QUIC, gRPC, HTTPUpgrade and XHTTP. ECH is Encrypted Client Hello. Hysteria 2 obfuscation uses Salamander or Gecko.

NekoBox discontinued support for Hysteria 1. It keeps your saved Hysteria 1 profiles, including those from subscriptions, so you can export them.

### Proxy engine

Choose **Settings > Connection > Proxy engine**. If you are connected, tap
**Apply** to rebuild the running configuration.

- **sing-box** is the default.
- **Automatic** uses sing-box for compatible Vision profiles, including
  Vision with REALITY. A fingerprint that only Xray supports stays on
  Xray. For other profiles, Automatic picks Xray for compatible REALITY,
  VLESS Encryption, XHTTP and gRPC settings and sing-box otherwise.
- **Prefer Xray** picks Xray for compatible VLESS, VMess and Trojan profiles.
  It keeps unsupported settings on sing-box.
- **Xray only** refuses incompatible settings for those three protocols.
  Other protocols, including WireGuard and OpenVPN, still use sing-box.

In the profile editor, choose **Proxy engine** to override the app setting
for one profile, including a hop in a chain. **Use app setting** removes
the override. The choice survives a subscription update. Shared links
carry the server settings, not your engine preference.

Open a profile's menu while connected to see the engine in the running
configuration and the reason for any fallback. A connection failure never
triggers a retry on another engine. Sing-box handles the Android VPN, DNS,
firewall, kill switch and routing with every choice.

Xray supports native TCP, WebSocket, HTTPUpgrade, gRPC and XHTTP, including
HTTP/3. Custom gRPC paths, authority and multi mode require Xray. Legacy
standalone QUIC, sing-box multiplexing, packetaddr, legacy VMess and custom
JSON overrides require sing-box. Some profiles, including mKCP, can use the
Xray protocol over a sing-box transport. **Xray only** rejects that
combination in a standard profile.

When Automatic uses sing-box in place of Xray for Vision, it still requires
TLS 1.3 and any ALPN you specified. Both paths block UDP port 443 with the
standard Vision flow. If your provider uses `xtls-rprx-vision-udp443`, select
that flow in the profile editor or import the link again. Older versions
dropped the suffix on import.

Xray v26.12.22 can still encounter a data race during bursts of Vision
XUDP traffic. This affects Vision profiles that run on Xray, including
native Xray JSON.

### Client profiles and Xray JSON

On Home, tap **+ > Manual settings > Custom config > Start from an example**.
Choose a protocol and replace the example server and credentials. Use the
JSON editor, not an OpenVPN `.ovpn` file. Keep certificates and keys inline.

- OpenVPN requires a CA certificate or a pinned peer fingerprint. OpenConnect
  supports Fortinet, F5 and Pulse. Other modes can request host scans or
  device information and are unavailable.
- IKEv2 and SSTP use a username and password. SSTP requires verified TLS.
- TrustTunnel uses HTTP/2 or HTTP/3. Standard MASQUE CONNECT-IP requires
  HTTP/3. WARP MASQUE needs an existing registration, including the tunnel
  addresses and keys. These examples do not register an account.

VPN endpoints run inside NekoBox. Use them alone or as the first hop in a
chain. They cannot install routes on Android or accept incoming connections.

**Xray outbound JSON** takes one VLESS, VMess or Trojan outbound. This
profile uses Xray even when the default is sing-box. Paste the outbound
itself or an `outbounds` array with one entry inside a JSON object. The
editor rejects unsupported settings, including separate DNS, routing and
inbound sections. XDRIVE requires encrypted VLESS and a dedicated Google
Drive folder or HTTPS S3 location. Its credentials travel with the profile,
so keep exports private.

Use `settings.multiplex` in a VLESS or VMess outbound for native Xray
multiplexing. Set `maxInnerConns` for TCP or `xudpMaxInnerConns` for UDP.
Vision only accepts an XUDP pool. `xudpProxyUDP443` accepts `reject`,
`allow` or `skip`. `skip` sends UDP/443 through the proxy without pooling.
XDRIVE requires pooling. The older `mux.enabled: true` format is rejected.

### XHTTP and FinalMask

For native HTTP/3, use `network: "xhttp"`, TLS and `alpn: ["h3"]`. The
importer also accepts `alpn: "h3"`. Leave the TLS fingerprint unset.
A list containing only `h2` requires sing-box because Xray can still
negotiate HTTP/1.1.

To download through a different endpoint, set `downloadSettings` in
`xhttpSettings` or its `extra` object. Give the download its own `address`,
`port`, `network: "xhttp"` and security settings. Both endpoints must use
verified TLS or REALITY. Either can use HTTP/3 with TLS. Use `packet-up`,
`stream-up` or `auto`. The two endpoints must reach the same XHTTP session.
They follow the same proxy chain and use the app's DNS rules.

Each endpoint accepts one matching FinalMask:

- TCP: `fragment` or a fixed `header-custom` exchange. Vision accepts
  fragmentation only.
- HTTP/3: `salamander` or `header-custom` in prefix mode. Salamander
  requires a password of 4 to 128 printable ASCII characters. For Gecko,
  add `packetSize` to the Salamander settings. Use an integer or a range
  from 512 to 1400, such as `1200` or `"512-1200"`.

Set one fixed header per direction. Use printable ASCII (`str`), pairs of
hex digits (`hex`) or standard padded Base64 (`base64`). Each header must
decode to 1 to 64 bytes. Match the peer's settings. Use an Xray JSON
outbound for these headers. NekoBox rejects scripts, hooks, file paths and
socket overrides.

Fragmentation allows up to 4,096 parts and five seconds of total delay per
write. If you omit `maxSplit` or set it to zero, NekoBox checks the write
size before sending the first part.

Some Xray Trojan servers reject a valid request if the first read contains
only part of the authentication line. This can cause an early EOF on XHTTP.
The fix belongs on the server. NekoBox does not retry the connection.

Native XHTTP accepts custom session IDs, padding, headers and XMUX.
Leave `cMaxReuseTimes` unset or zero. Header and cookie uploads default
to 6 KiB per POST, with limits of 48 KiB and 128 chunks per POST.

### Encrypted Client Hello

ECH hides the inner TLS server name from observers on the network. The
server IP and the outer name are still visible. The server must support
ECH. Don't combine ECH with Reality or turn off SNI.

In an HTTPS, VMess, VLESS, Trojan, AnyTLS or TUIC 5 profile, turn on **Enable
ECH** and enter a server name. Leave **ECH config** blank to get the key from
an HTTPS DNS record, or paste the server's Base64 list or ECH CONFIGS PEM
block. Hysteria 2 requires the list. An Xray link can override the lookup
name with `name+https://…`. NekoBox uses its configured resolver, not the
URL from the link. Choose encrypted DNS if you want to hide that lookup.

Automatic ECH uses a NekoBox link when a standard link would lose the
setting. Older versions may not read the new AnyTLS and TUIC fields.

### Tailscale

A Tailscale profile joins a tailnet with an auth key. Without a key, the app asks you to sign in through the browser. Set Control URL to use Headscale or another coordination server.

Choose an exit node from the tailnet to send internet traffic through it. Without one, the profile reaches tailnet addresses and MagicDNS names but not the internet. Turn on Use tailnet subnet routes to reach subnets that other nodes advertise.

Open Tailscale status from the profile editor to see this node and its peers, ping a peer or change the exit node without restarting the VPN. With the service off, the screen can also check a saved profile or sign it in.

To put other proxies in front of Tailscale in a chain, turn on Always use DERP. Otherwise direct peer connections leave from the device and skip those proxies.

### Nebula

The Nebula screen joins one [Nebula](https://github.com/slackhq/nebula) network alongside the selected profile. Hosts on the network stay reachable while other traffic follows the profile and your rules.

Import a `config.yml` whose `pki` section holds the CA, this device's certificate and its key inline rather than as file paths. The app saves it only if the CA signed the certificate and the key belongs to it. Overlay addresses and `tun.unsafe_routes` go through Nebula, private ranges included when Bypass LAN is on. Each unsafe route takes a single `via` gateway, and that gateway's firewall needs `default_local_cidr_any: true` or a `local_cidr` rule to let the traffic in.

The app turns off the config's SSH server, metrics and lighthouse DNS. Exports and full custom configs leave the network out.

### Tailcat

A Tailcat profile lets the apps you pick reach one computer that runs [tailcat](https://github.com/tailscale/tailcat) `serve`, with no account or coordination server. Those apps connect to `server.tailcat` and a port. Other apps on the phone cannot use it.

The profile runs beside the selected profile while the VPN runs, so you never select it. The Tailcat screen in the menu lists these profiles with their apps, key, exit node and any problem the running VPN reports. Import the computer's address from its QR code or the clipboard, pick the apps under Apps that may use it, and create this device's key for the computer's `--allow` list. With Exit node on, routing rules can also send those apps' other traffic through the computer.

Tailcat needs Android 10 or later and VPN mode. The computer's ports take TCP only, and UDP through an exit node takes datagrams up to 1232 bytes. The sidecar adds 6 to 7 MiB to the download and about 16 to 18 MiB to the installed app. Backups hold the device key. [TAILCAT.md](TAILCAT.md) covers setup, the limits and what the address and key give access to.

## Subscriptions

To add a subscription, open Groups, create a group, set its type to Subscription and enter the link. To add single profiles, use Add profile on Home. It reads the clipboard, a file or a QR code.

The app reads these formats:

- Share links, one per line or Base64-encoded
- Clash and Mihomo configurations
- sing-box outbounds, imported as Custom Config profiles
- Shadowsocks and ShadowsocksR JSON
- Hysteria 2 client configurations
- WireGuard and AmneziaWG `.conf` files

The app imports share links from Xray panels such as 3x-ui as the panels generate them. These include `wireguard://` links, AmneziaVPN `vpn://` links, links with the `ech` parameter and VMess links with flattened XHTTP settings. It runs Shadowsocks over WebSocket through its built-in `v2ray-plugin`. Other Shadowsocks transports have no sing-box equivalent, so the app skips those links.

VLESS, Trojan and VMess links over TLS keep Xray's certificate checks. `pcs` holds SHA-256 fingerprints of the server certificate or of the certificate authority that signed it, and `vcn` holds names to check the certificate against. A profile with a pinned server certificate trusts it even when it is self-signed. A pinned authority becomes the only one the profile trusts, and the certificate must still fit the server name. The profile editor shows both under TLS, as Pinned certificate fingerprints and Names to check the certificate against. Allow insecure does not turn them off.

The app imports server profiles and drops the rest of the source, such as routing rules, DNS settings, inbounds and proxy groups. Every import from the clipboard, a file, a QR code or a profile link opens the import preview first. It lists what the source dropped, the entries it could not read and every profile with a checkbox. Profiles the target group already has, and repeats within the import, come unticked. Only the ticked profiles are added. A duplicate you tick again is added as a new profile.

Subscription format, in the group's settings, sets the format that the app asks for in its User-Agent header. Providers can ignore the request. The NekoBox default prefers Clash and Mihomo. You can ask for share links or sing-box outbounds instead, or choose Auto. Auto tries each format, keeps the one that gives the most profiles the app can import, and moves to another if that one stops working.

Updates keep a profile that the provider stopped listing if you selected it or a rule, chain or group uses it. If the provider switches formats, the app asks before an update replaces your profiles, because replaced profiles lose their traffic history and custom settings. Background updates keep the old profiles until you update by hand.

In the group's settings, you can add up to five HTTPS backup links. The app tries them in order if the main link fails.

New subscriptions send a device ID. Providers that count devices, such as [3x-ui](https://github.com/MHSanaei/3x-ui), [Marzban](https://github.com/Gozargah/Marzban) and [Remnawave](https://github.com/remnawave/panel) panels, refuse an app without one or send it a placeholder server. The app sends `X-HWID`, a random ID for this install, along with `X-Device-OS`, `X-Ver-OS` and `X-Device-Model`. It sends these headers over HTTPS and leaves them out of plain HTTP requests. To stop it for a group, turn off Send device ID under More options in the group's settings. Subscriptions you already had keep their setting.

### Provider metadata

The app reads these keys from response headers, or from `#key: value` lines at the top of the subscription. If both carry a key, the app uses the header. An update that omits a key clears its old value.

| Key | Effect |
| --- | --- |
| `profile-title` | Names the group. Plain text, or Base64 after a `base64:` prefix. |
| `subscription-userinfo` | Shows traffic use and the `expire=` date on the group. `expire=0` means no expiry. With notifications allowed, the app reminds you once a day in the last three days and once after expiry. |
| `support-url`, `profile-web-page-url` | Adds the link to the group's menu. Accepts HTTP and HTTPS links. |
| `announce` | Shows up to 200 characters on the group. Plain text, or Base64 after a `base64:` prefix. |
| `profile-update-interval` | Sets the update interval in hours and turns on automatic updates each time the provider changes the value. Between changes, your own setting stays. |
| `new-url`, `new-domain` | Proposes a new HTTPS link, or the current link on a new host. |
| `fallback-url` | Proposes an HTTPS backup link. |
| `routing` | Delivers a routing profile. See [Routing profiles](#routing-profiles). |

Proposed links appear in the group settings. The app starts using one after you accept it. From then on, updates send the subscription's credentials to that link, plus the device ID unless you turned it off.

## DNS filtering

Open **DNS** in the drawer. To keep using your VPN, leave **Selected profile**
on and turn on **Filter DNS requests**. The built-in ad list works offline,
even in Global mode. Tap **Apply** to update a running connection.

To filter DNS without a server profile, stop the connection and choose a
**Standalone DNS** resolver. Both local modes use Android’s VPN slot.
**Neither hides your IP address.** They leave your selected profile intact.

- **DNS only** captures system DNS. Other traffic goes directly over your
  network. If the kill switch is on, this mode requires an explicit exception.
  Android’s Block connections without VPN prevents this choice.
- **Full local tunnel** routes traffic through the device and intercepts DNS
  on port 53. Choose this to keep the kill switch during restarts.

A hosted resolver such as Control D applies its own policy. Choosing one
doesn't install a list. To filter locally, open **Additional lists** and pick
a file or download a list while connected. Online lists check for updates
daily on unmetered connections while the VPN is running. Local exceptions
cannot undo blocks at the resolver or in Routing.

**Secondary DNS** is optional in local modes. If the primary resolver is
unreachable, NekoBox can retry once with the encrypted resolver you chose.
That provider sees the retried name. A block, an empty successful answer or
a name that doesn't exist does not trigger a retry.

Open **Personal rules** to edit the Allow and Block tabs. Save writes both
tabs together. Use one name per line: `example.org` matches only that name,
and `*.example.org` matches its subdomains. **Per-app rules** take priority
over these rules. An exempt app skips the filter entirely. Android apps
sharing a UID share their rules. If the same name is both allowed and
blocked for that UID, the block wins. Unidentified queries use global rules.

**Check a domain** previews a name, record type and app without a lookup.
**DNS coverage** checks the running filter with a random local test name.
That result applies to NekoBox, not every app. Private DNS, in-app encrypted
DNS, HTTP proxy requests and direct IP connections can bypass filtering.
FakeDNS answers have no real aliases to check. DNS coverage lets you switch
to real answers after confirming the change.

### ECH for DNS resolvers and websites

In the drawer, open **DNS > ECH for DNS resolvers**. Choose a named DoH
or DoT endpoint and enter the provider's bootstrap IP and ECH config.
This avoids looking up the resolver through itself. Changing the endpoint
requires updating or disabling its ECH config before you can use it again.
If Standalone DNS requires ECH, Secondary DNS must also use ECH or be off.

**Check a site for ECH** looks up HTTPS and SVCB records through the active
NekoBox VPN on Android 10 or later. It does not open the site. DNS can show
that a server advertises ECH but cannot prove a browser negotiated it.
NekoBox cannot turn ECH on for another app.

### Importing DNS lists

In addition to plain names and hosts entries, text lists support a subset
of AdGuard DNS syntax:

- `||example.org^` covers the name and its subdomains. `|example.org|`
  matches just that name. `||ad*.example.org^` also matches `ads.example.org`.
- `@@` makes an exception. `$important` raises priority.
- `$dnstype=A|AAAA` limits a rule to address queries. `$dnstype=~TXT`
  excludes TXT. CNAME checks use the alias record type.
- `||example.org^$badfilter` disables the matching `||example.org^` rule
  in that list, regardless of order.
- `@@||example.org^|` allows that name and its subdomains. A single leading
  bar in `@@|example.org^|` limits the exception to the exact name.
- [AdGuard's URL filter](https://github.com/AdguardTeam/urlfilter) handles
  additional DNS patterns, including bounded regular expressions and
  `$denyallow`. For example, `||example.org^$denyallow=mail.example.org`
  blocks the domain except for the mail host and its subdomains.

**Allow DNS rewrites** is off for every list by default. In a saved list's
details you can authorize that source to return its own answers with
`$dnsrewrite`. This can redirect connections and also applies to future
updates. Enable it only for publishers you trust. If several sources can
rewrite a name, the first matching authorized list wins. Existing blocks,
exceptions, reserved names and address overrides take precedence. Imported
files from earlier versions need to be imported again for the new syntax.

Unsupported conditions are skipped, not turned into unconditional rules.
Open a list's details to see skipped counts and reasons. A skipped exception
can cause an unwanted block.

For a signed HTTPS list, enable **Require an Ed25519 signature** and paste
the publisher's 32-byte public key in Base64 from a trusted source. For
`list.txt`, NekoBox downloads `list.txt.sig` with the same query string.
The signature must be 64 raw bytes over the exact downloaded list. Updates
that fail verification leave the previous copy in place. HTTPS alone does
not verify a publisher signature. A valid signature proves who signed the
bytes, not how recently they were published.

### DNS activity

Query history is off by default. If you enable it, NekoBox encrypts up to
5,000 entries on this device for 1, 6 or 24 hours. Turn it off to delete
them. Backups exclude history, local lists, exceptions and mode choices.

## Routing

Open Routing in the drawer. The Settings tab has Global mode, routing profiles,
LAN bypass, traffic sniffing, destination lookup, IPv6 and rule lists. Open My
rules to edit your rules. Subscriptions with rules have their own tabs. Selecting
a tab lets you inspect the rules without switching to them.

The first enabled rule that matches decides where traffic goes. Rules can match
apps, domains, IP addresses, ports, TCP or UDP, the detected protocol, or a rule
set in `.srs` or `.json` format. A rule can use the proxy or a specific profile,
go Direct (without the proxy, still inside the VPN), or block the traffic.
Everything else uses the selected profile. Check a site or app previews your
saved settings without monitoring live traffic.

For split tunneling, tap Split tunneling in the main Settings screen. Choose
whether only selected apps use the VPN or selected apps skip it. Turn on Show
system apps to include them in the list. Hiding them keeps your selections.

Global mode skips routing rules. Split tunneling, Bypass LAN and the routes to
Tailscale, Tailcat and Nebula still apply. If the VPN is running, tap Apply to
use your changes to Global mode or split tunneling.

A domain or app rule can also send matching DNS queries through the rule's proxy, so the lookups leave through the same exit as the traffic. You can give it a custom resolver. This setting, DNS through this proxy, is off by default. Those queries do not fall back to another resolver if the proxy fails.

A Proxy Chain profile connects through several profiles in order. Add exit proxy, in the ⋮ menu on Home, builds a chain from the selected profile to an exit profile you pick, then selects it and reconnects. In a group, Automatic selection uses the member with the lowest test latency and switches if that member fails or a faster one recovers.

### Automatic selection

Edit a saved group under **Groups > More options**. Turn on **Use selector**
and **Automatic selection**. The first group with responding servers wins.
Under **Backup groups**, choose which groups to try next, in order.

**Allowed server countries** uses the offline GeoIP database to check fixed
server addresses, not exit locations. A filter excludes hostnames, chains,
custom configurations and unknown locations. If nothing qualifies, NekoBox
refuses to start rather than ignoring the filter.

**Balance connections** spreads new connections across responding servers
in the highest-priority available group. Existing connections stay on their
original server. Sites that see your IP change may sign you out.

Backups with advanced group settings use version 5. Native Xray profiles,
engine overrides, custom gRPC settings and the **Xray only** default
require version 6. Older apps refuse backups they cannot read safely.

### Routing profiles

A routing profile saves your routing rules, DNS settings and split tunneling settings under one name. Manage them in Routing > Routing profiles. Each profile says whether switching to it restores only its rules or also its DNS, split tunneling and routing options; the app asks before replacing your settings. You can export a profile to a file, or to the clipboard as an `sn://routing/` link that carries the export JSON in Base64.

Opening a link, or importing one from the clipboard or a file, asks for confirmation and adds the profile without switching to it. An import replaces any profile with the same name. If you replace the active profile, its new rules and settings take effect at once.

A subscription can deliver one routing profile through the `routing` key, or as a link on its own line in the body. The app stores that profile apart from yours and refreshes it on each update. It takes the rules and leaves your DNS, app and other settings alone. You decide whether to switch to it.

The app also reads Happ and INCY routing links in the form `<scheme>://routing/add/<base64>`. It turns their domain and IP lists into block, proxy and direct rules, and reports the settings it leaves out. Provider requests to turn routing off, or to switch to the delivered profile, have no effect.

## Leak protection

Settings > Leak protection has these controls:

- Kill switch keeps the VPN interface up while the proxy restarts or fails. Tunneled apps lose their connection instead of reaching your network outside the tunnel. Apps you excluded from the VPN keep direct access. Stop the service to release the block.
- Always-on VPN and Block connections without VPN open Android's own settings. They also cover the time when the app's process is not running, which the kill switch cannot do.
- WebRTC leak protection rejects STUN, and TURN on its standard ports, inside the tunnel, so websites cannot use WebRTC to find your addresses. Voice and video calls in tunneled apps may stop working.
- Simulate location, under GPS spoofing, gives apps the approximate location of the proxy's exit IP address, or coordinates you enter. It is off by default and needs this app set as the mock location app in Developer options. All apps see the simulated location, Maps and navigation included, so turn it off from its notification before you navigate. The app looks up the exit location through the proxy, at ipapi.co unless you change the location service.

These controls work in VPN mode. A running service does not prove that protection works, so run a connection test after each start or reconnect.

The app's own requests, such as subscription updates, rule set downloads and the update check, trust only the certificate authorities built into Android, or on Android 8 and older the core's copy of Mozilla's list. A certificate authority you installed in Android Settings counts only after you turn on Trust certificates installed in Android Settings under Settings > TLS security and restart the app. Proxy connections, DNS and Tailscale follow the core's own rules.

## Automation, sharing and diagnostics

Network automation, under Settings > Connection, acts when the device joins mobile data, Ethernet, any Wi-Fi network or a Wi-Fi network you name. A rule can connect with a profile, switch profiles or disconnect. Android hides Wi-Fi names from apps without the location permission, so rules for a named network need it.

Share connection, in the ⋮ menu on Home, lets other devices use your connection through an HTTP and SOCKS5 proxy with a generated username and password. The proxy listens on all of the device's IPv4 networks, Wi-Fi and hotspot included, so anyone there with the credentials can connect. Regenerate the credentials to lock out devices that hold the old ones.

The ⋮ menu on Home tests profiles by URL test, TCP ping or ICMP ping. A URL test checks that the server reaches the internet. Under Tools > Network, the connection check shows what your connection reveals: its public addresses, the DNS servers that resolve your lookups, where IPv6 and UDP leave, and whether the address is on public VPN, datacenter or Tor lists. NAT behavior tests how your NAT maps and filters UDP, using a STUN server.

On the Backup screen, in the drawer, you can save profiles, routing rules and settings to a file or to WebDAV, and restore them. Backups contain your server credentials, so they are encrypted with a password you enter each time, unless you choose Export unencrypted. A forgotten password cannot be recovered. Automatic backups, off by default, put an encrypted backup into a folder you choose after changes and keep the newest ones.

On a profile's menu, **Speed test** measures download and upload through
that profile. It uses 4 MiB down and 1 MiB up, plus network overhead. Setup
time counts toward the result. **Check services** shows the exit country
reported by Cloudflare and the responses from Google, GitHub and OpenAI.
Both checks use Cloudflare DNS over HTTPS through the selected profile.
Each service sees the exit IP. A response does not prove that a specific
account or title is available.

## Home screen

The Connection widget connects and disconnects with its orb. Wider placements add the profile, its group, the state and the upload and download speed. Taller ones add your favorite profiles, then your recent picks. Tap one to switch to it, or to connect with it while the VPN is off. The widget follows the app's palette. To use your wallpaper's colors on Android 12 and later, turn on Material You colors for widgets under Settings > Appearance.

The Quick Settings tile connects and disconnects too. While connected it shows the profile.

App icon, under Settings > Appearance, switches between Classic, Black and No plate. Some home screens remove the icon and its pinned shortcuts when it changes. On Android 13 and later, every icon takes the system tint when themed icons are on.

## Local API

The local API lets scripts on the device, or on a computer through ADB, operate the app over HTTP. It is off by default. Turn it on under Local API in the navigation drawer. Each time you turn it on there, it gets a new token and a random loopback port, shown on that screen. Its token grants administrative access to the app, including credential export and backup restore, so keep it private. [API.md](API.md) covers setup, the command list and the Python client.

## Usage and crash reporting

The Help to improve switch, under Settings > Advanced, turns PostHog and Sentry reporting on or off together. The app asks once at first start and sends nothing until you answer. A build without PostHog or Sentry settings sends nothing to that service and never asks.

Reports leave out exception messages, profiles, credentials, traffic, logs, and account or hardware identifiers. Session replay, screenshots, performance tracing and native crash capture stay off. The official build sends reports to a server run by the developer, which passes them on to PostHog and Sentry, so the services see that server's address rather than the one the reports came from.

Turning reporting off stops it in the app and VPN processes without restarting the VPN. A request already in flight may still arrive. The app deletes PostHog's event queue when you turn reporting off. It starts a new queue each time reporting starts, so it does not send events left from an earlier session. Sentry keeps reports in memory and loses unsent ones when the process exits. Crashes still go to the app's own log.

<details>
<summary>Reporting from your own build</summary>

Create a PostHog project and a Sentry project. Put their public ingestion settings in environment variables or in the `local.properties` file, which Git ignores:

```properties
POSTHOG_PROJECT_TOKEN=phc_example_project_token
POSTHOG_HOST=https://us.i.posthog.com
SENTRY_DSN=https://examplePublicKey@o0.ingest.us.sentry.io/0
```

Replace the examples with values from your project dashboards. EU PostHog projects use `https://eu.i.posthog.com`. A self-hosted PostHog instance or proxy must serve the capture v1 route, `/i/v1/analytics/events`. Environment variables override `local.properties`. An empty token or DSN turns that service off. Rebuild the app after you change these values.

The build embeds these values in the APK, so use public ingestion keys. It rejects PostHog personal API keys, which start with `phx_`. Keep Sentry auth tokens out of these settings too. Release builds keep Java and Kotlin class names and line numbers, so Sentry shows readable stack traces without uploaded mapping files. Native Go and NDK crashes stay in Android's local logs.

</details>

## License

[GNU General Public License v3.0](LICENSE)
