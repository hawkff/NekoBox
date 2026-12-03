# libtailcat

NekoBox's Tailcat sidecar: one [tailcat](https://github.com/tailscale/tailcat) client behind a SOCKS5 server on
a private unix socket. Built by `buildScript/lib/tailcat.sh` into `app/executableSo/<abi>/libtailcat.so`, with
`buildScript/lib/tailcat-android.patch` applied to the tailcat module (Android keeps `netns` enabled, so every
socket goes through the protect hook, and `NetMonHook` hands the sidecar the client's network monitor). The core side is the `tailcat` outbound in `libcore/protocol/tailcat`.

The outbound is off unless the process turns it on: `libcore.SetTailcatOutboundEnabled(enabled bool)` (from Kotlin
`Libcore.setTailcatOutboundEnabled(Boolean)`), process-wide, default false. While it is off any configuration with a
`tailcat` outbound, generated or custom, fails to build with the fixed error "tailcat outbound is not available in
this build". The app turns it on once at core init, before any configuration is built or checked, in every build:
Tailcat profiles build their outbound; outside debug builds the app refuses any other `tailcat` outbound itself.

## Commands

| Command | Input | Output |
| --- | --- | --- |
| `run` | one JSON config line on stdin; stdin stays open | JSON event lines on stdout |
| `genkey` | none | `{"private":"privkey:<64 hex>","public":"nodekey:<64 hex>"}` |
| `pubkey` | a private key on stdin | `{"public":"nodekey:..."}` or `{"ok":false,"code":"malformed"}` |
| `parse` | an address on stdin | `{"ok":true,"hybrid":false,"psk":true,"relay":"default"}` (`relay` is `embedded` when the address carries its relay) or `{"ok":false,"code":"not_tailcat"}` (also `legacy`, `malformed`) |

`genkey`, `pubkey` and `parse` work offline, read at most 2048 bytes (more is `malformed`), never repeat their
input and exit after 2 s at the latest.

## `run`

Config line (`v` 1; `socket` and `dns_socket` required; paths relative to the working directory):

```json
{"v":1,"address":"tcEXAMPLEonlyNOTaREALaddress","client_key":"","derp_map_url":"","exit_node":false,
 "exit_dns":"1.1.1.1","socket":"tailcat/7-k3f9.sock","dns_socket":"tailcat/7-k3f9.dns.sock",
 "cache_dir":"../cache/tailcat",
 "diag":{"relay_only":false,"relay_websocket":false,"exit_after_ms":0},
 "default_interface":"wlan0","interfaces":[{"name":"wlan0","index":3,"mtu":1500,"up":true,"loopback":false,
 "pointToPoint":false,"multicast":true,"addresses":["192.0.2.10/24"]}]}
```

- `client_key`: `privkey:...`, or empty for one key generated at start and kept for the run. `exit_dns`: an IPv4 or
  IPv6 literal, default `1.1.1.1`. `cache_dir`: accepted and unused: no relay list is kept, in memory or on disk; each
  connection's list is fetched fresh, so its relays named only by host are always resolved again (see below).
- `interfaces` and `default_interface`: the device's interfaces when the app started this generation, in the shape
  libcore's Tailscale getter reads, without the VPN's own interface, and the default network's interface (empty
  without one). A list with an empty or repeated name or an address that is not a prefix refuses the start with
  exit 2; an empty list is a device without networks. The Android build requires the list (absent: exit 2, before
  anything is touched) and makes it netmon's only interface source before anything is served: netmon then never
  tries `net.Interfaces`, whose netlink bind Android denies, nor tailcat's fallback, whose UDP dial is unprotected.
  So magicsock advertises the local addresses; they are data, nothing binds or dials them. tailcat-android.patch
  adds `tailcat.NetMonHook` for the client's network monitor. The host build accepts the fields and keeps
  `net.Interfaces`.
- Identity lock (no config field; a `lock_file` field is refused with exit 2): with a saved `client_key` the
  sidecar locks `tailcat-locks/id-<first 32 hex digits of SHA-256 of the 32-byte node public key>.lock`, so one key
  cannot run under two socket names; a keyless run locks `tailcat/<socket name>.lock`. `tailcat-locks/` is created
  0700 or accepted only as a directory (not a link) of the sidecar's UID that group and others cannot write;
  anything else is refused with exit 2 and left as it was. The lock is a write record lock on the whole file, an
  open file description lock (`F_OFD_SETLK`; `F_SETLK` on kernels without it). It conflicts with the POSIX locks of
  Java's `FileChannel.tryLock` in other processes, so the app sees a live child, and only the end of the process
  releases it, however it ends (the descriptor is never closed earlier). Lock files are never removed, so every
  generation locks the same inode. While the lock is held elsewhere the sidecar retries for 3 s, then prints
  `{"event":"error","code":"key_busy"}` and exits 3.
- Environment: every `*_PROXY` and `TS_*` variable is removed before any Tailscale package reads it.
  `TAILCAT_PROTECT_PATH` names libcore's protect server; a service-mode start always sets it. Every INET socket is
  then handed to it and a protect server that does not answer fails the dial. In the Android build every run
  needs it: absent or empty refuses the start with exit 2. Only the host build keeps a test mode without
  protection, when the variable is not set at all (empty still exits 2).
- After the config line, stdin takes requests, one JSON object per line: `{"cmd":"audit"}` prints
  `{"event":"audit","inet":N,"unprotected":M,"oversize":K}`: open INET sockets and those never protected, matched by
  socket inode (not descriptor number), and UDP datagrams over 1232 bytes dropped so far (requests and replies).
  The ledger of protected inodes stays locked from the scan to the count; a socket whose protection is still in
  flight counts as unprotected. When `/proc/self/fd` cannot be read completely the answer is
  `{"event":"audit","error":"incomplete"}`.
  `{"cmd":"interfaces","default_interface":"wlan0","interfaces":[...]}` replaces the list as the config's fields do
  and has the client's network monitor compare it with the last one, so a changed network reaches the tunnel at
  once; it prints nothing, and a malformed one is ignored whole. The app sends one whenever the network under the VPN
  changes, is lost or changes its addresses. A request line over 64 KiB is skipped with
  `{"event":"error","code":"command_too_long"}` and the sidecar keeps running; other lines are ignored. The sidecar
  stops when stdin closes or on SIGTERM.
- `diag.socket_events` (debug builds only, like all of `diag`): `{"event":"socket","inode":N,"state":"protected"}`
  or `"refused"` as each INET socket is handed to the protect server, and `"closed"` when a protected socket is
  seen gone (checked every 500 ms), so a test can match every socket's inode, short-lived ones included, with
  the protect server's answers.

Events (stdout, one JSON object per line, never an address, a key or a peer endpoint): `{"event":"listening"}`,
`{"event":"up","path":"relay"}` (first answer from the peer; no relay is ever named, in events or in the status
header, since a relay's label comes from the address or the relay list and can be a host name),
`{"event":"error","code":"..."}` with `address_invalid`, `address_legacy`, `no_answer`, `protect_refused`,
`dns_unavailable`, `map_unavailable`, `lookup_refused`, `key_busy` or `socket_busy`, each printed once until another error or `up`, and audit
answers. Library logging is discarded; stderr stays empty.

Exit codes: 0 stop (stdin closed, SIGTERM); 1 crash, also the early exit `diag.exit_after_ms` asks for; 2 config
unreadable or cannot listen (do not restart); 3 `key_busy` or `socket_busy` (retry).

## Listener

`socket` and `dns_socket` must be two different names directly in `tailcat/` (letters, digits, `.`, `_`, `-`, at
most 64, not starting with `.`, not ending in `.lock`, which is reserved for each socket's lock); the libcore outbound enforces the same for its options, so a custom configuration
cannot point either elsewhere. `socket` is a unix stream socket, 0600, in `tailcat/`, which the sidecar creates 0700
or accepts only as a directory (not a link) of its UID with exactly that mode; anything else is refused with exit 2
and left as it was. Every binder of a socket path (the sidecar for `socket`, the libcore outbound for `dns_socket`)
first takes that path's lock, `tailcat/<socket name>.lock` (the keyless identity lock is the same lock), and holds
it until the socket is gone: two starts naming one path are serialized whatever their identities. A start that
cannot get it within 3 s prints `{"event":"error","code":"socket_busy"}` and exits 3. Under the lock, an existing
entry at `socket` is removed only when it is a socket of this UID that refuses connections (left by a killed
generation); a regular file, a link or a live listener there is refused untouched. The socket is removed on a
clean stop. Clients of the other sockets (the DNS endpoint, the protect server) connect only when the path, not
followed, is a socket of the sidecar's UID. Each connection must come from the same UID (`SO_PEERCRED`) or is closed
before a byte is read. SOCKS5 with "no authentication" only; only CONNECT (BIND and UDP ASSOCIATE get `0x07`); a request whose version or
reserved byte is wrong is closed.
CONNECT to `sp.v2.udp-over-tcp.arpa` switches the stream to UDP over TCP v2 (sing's `common/uot`, connect and
per-datagram modes).

| Destination | Action |
| --- | --- |
| `server.tailcat:<port>` | the peer itself (`DialTCPPort`, `DialUDPPort`) |
| `status.tailcat:80` (TCP) | the status responder: for each bodyless GET or HEAD, once its headers (at most 8 KiB, within 10 s) arrived, one fresh discovery ping, then `204` with `X-Tailcat-Path: direct` or `relay`; no answer, a body, an `Expect` header or another method closes the connection without a response |
| an IP, `exit_node` true | through the exit node (`DialTCP`, `DialUDP`) |
| another name, `exit_node` true | resolved by `exit_dns` through the exit node (UDP, TCP after a truncated answer), IPv4 preferred |
| any other `.tailcat` name, or anything with `exit_node` false | SOCKS reply `0x02` at once; dropped in a UDP stream |

Tunnel dials time out after 10 s (reply `0x04`); without a usable address every connection gets `0x01`. A UDP flow
closes after 2 minutes without datagrams; datagrams over 1232 bytes are dropped and counted, in both directions.
The UDP over TCP request must arrive within the 10 s handshake deadline, the rest of a frame within 10 s of its
first byte, and a frame written to the stream must be taken within 10 s, or the stream is closed.

## Lookups of the sidecar itself

The sidecar resolves every name it dials itself and dials numbers only. Go's resolver is never used for a name:
with two or more addresses it sorts them by RFC 6724 (`net/addrselect.go`), opening a plain UDP socket per
candidate that no protect hook sees, and it reads the hosts file before asking any DNS server.

- Its own resolution sends length-prefixed A and AAAA queries for a name, once, to `dns_socket` (served by the
  core's `tailcat` outbound, answered by Direct DNS) and keeps the first A and the first AAAA record. It never reads
  the hosts file. `.tailcat` names are refused before anything is sent. Both are asked at once, and a family that
  has not answered yet is pending, not absent: a lookup made for a dial may take at most half of the dial's time
  (relays) or two thirds (the relay list host), and only a family still silent then counts as having none.
- The relay list host (`http.DefaultTransport`, which only the relay list fetch uses) is dialed at those numbers,
  IPv4 first, without a proxy; when IPv4 fails, a pending IPv6 answer is still awaited and tried.
- Relays named only by host, in a fetched relay list and in an address that embeds its relay, get both families'
  addresses filled in before the library sees them (`"none"` for a family without one, the library's "do not use
  this family"), so the library dials numbers; IPv6 dials of a dual-stack relay keep its AAAA. A relay name that
  does not resolve fails the fetch (or the first connection) instead of being left to the library; a relay that
  already has a number for one family keeps it, and the lookup of its other family is bounded to a second.
- `net.DefaultResolver` and dnscache's resolver refuse every DNS question; a library path that still asked them
  fails and prints `{"event":"error","code":"lookup_refused"}`.

`tailscale.com/net/dnsfallback` and `tailscale.com/control/controlclient` are linked into the binary (plan 5.5
assumed they were not): tailcat imports packages that import them. Neither can run here. dnsfallback's bootstrap
lookups through Tailscale's relays are installed only as a `dnscache.Resolver.LookupIPFallback` by the control
client (`control/controlclient/direct.go`, `control/controlhttp`) and by logtail (`logpolicy`, omitted by the
build tags); tailcat never creates a control client. The sidecar also clears `dnscache.Get().LookupIPFallback` at
start, and relays named only by host never reach dnscache: with failed DNS such a relay fails instead of falling
back.
