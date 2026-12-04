# Tailcat

A Tailcat profile lets the apps you pick reach one computer that runs
[tailcat](https://github.com/tailscale/tailcat) `serve`. Those apps reach the
computer by the name `server.tailcat`. Other apps on the phone cannot use it.

tailcat builds a WireGuard tunnel from Tailscale's parts, without an account or
a coordination server. The computer's Tailcat address holds what a client needs
to find and authenticate the computer, so keep the address secret.

## What the profile does

- The profile runs beside the selected profile while the VPN runs. You never
  select it: a tap on its row offers Edit.
- The Tailcat screen shows each profile with its apps, this device's key and
  the exit node. A line under the name says whether the VPN is off and names
  a problem the running VPN reports, such as a key in use by a test.
- Apps that may use it lists the apps that reach the computer. With no apps,
  the profile is off.
- A listed app that connects to `server.tailcat` and a port reaches that port
  on the computer. You need no routing rule for that.
- With Exit node on, routing rules can also send the listed apps' other traffic
  through the computer. See [Exit node](#exit-node).
- The tunnel starts with the first connection and stays up until the VPN
  stops.
- The latency on the profile's row is one round trip to tailcat on the
  computer. It does not test SSH or a served port.

## Setup

This example gives Termux SSH access to the computer. Install tailcat on the
computer first, as its [install page][tailcat-install] describes. NekoBox
refuses addresses from older tailcat versions. If it says so, update tailcat on
the computer.

[tailcat-install]: https://github.com/tailscale/tailcat/blob/main/INSTALL.md

1. On the computer, create a server key for this phone. tailcat saves it under
   the name `phone` and prints the computer's address:

   ```sh
   tailcat genkey --key=phone --fixed-region
   ```

   `--fixed-region` picks the nearest relay once and stores it in the address.

2. To show the address as a QR code, run this. `--allow=none` lets no device
   in yet. Stop it with Ctrl-C once you have scanned the code.

   ```sh
   tailcat serve --key=phone --allow=none --qr
   ```

3. In NekoBox, open Tailcat from the menu, tap Add and then Scan QR code.
   Import from clipboard takes a copied address too, and Manual settings opens
   an empty profile where you can paste it. An address imported on Home, from
   a link or by the scanner opens the Tailcat screen too.

4. In the profile, tap Create key under This device's key. Tap the key to copy
   it and bring it to the computer. It starts with `nodekey:`.

5. Under Apps that may use it, pick Termux, then save the profile.

6. In Termux, run `pkg install openssh` and `ssh-keygen -t ed25519`. Put the
   public key, `~/.ssh/id_ed25519.pub`, in a file on the computer that holds
   only the keys of this phone's SSH apps, for example
   `~/.config/tailcat/phone.authorized_keys`. Do not reuse your general
   `~/.ssh/authorized_keys`.

7. On the computer, serve SSH to this phone only. Replace `PHONE_KEY` with the
   key from step 4:

   ```sh
   tailcat serve --key=phone --log --allow=PHONE_KEY \
     --ssh-authorized-keys="$HOME/.config/tailcat/phone.authorized_keys" ssh
   ```

   With `--allow`, the computer ignores every other device. `--log` prints each
   client and each connection it opens. To use the computer's own SSH server
   instead, serve its port: `tailcat serve --key=phone --allow=PHONE_KEY 22`.

8. Connect NekoBox in VPN mode. In Termux, run `ssh server.tailcat`. The
   session runs as the user who started `tailcat serve`.

The address stays the same each time `tailcat serve --key=phone` starts.

### Exit node

An exit node sends the listed apps' other traffic out through the computer's
network.

1. On the computer, add the `exit-node` service, for example
   `tailcat serve --key=phone --allow=PHONE_KEY exit-node`.
2. In the profile, turn on Exit node.
3. Tap Send all traffic of these apps through this profile. It opens a routing
   rule for the profile's apps. Any routing rule can name the profile instead.

A routing rule sends only the profile's own apps to it. For other apps, NekoBox
refuses what the rule matches. Names go to the DNS server behind the exit node,
1.1.1.1 unless you set another IP address. With Exit node off, the profile
reaches only `server.tailcat` and refuses other destinations at once.

## Limits

- The computer's ports take TCP only. UDP works through an exit node, for
  datagrams up to 1232 bytes. NekoBox drops larger ones.
- Ping does not work. ICMP does not cross the tunnel, and the app's ICMP and
  TCP ping tests skip Tailcat profiles.
- NekoBox answers every connection to port 53 as DNS itself, so apps cannot
  reach a DNS server on the computer by name.
- Set Android's Private DNS to Automatic or Off. With a provider's host name,
  apps ask that provider instead of NekoBox, and `server.tailcat` does not
  resolve.
- Every app gets the same DNS answer for `server.tailcat`, because Android
  shares cached answers between apps. NekoBox decides per app when the app
  connects: an app outside the list can learn the address, and NekoBox refuses
  its connection. Every other name under `.tailcat` is refused for every app.
- That answer lasts 10 minutes. After you change FakeDNS or IPv6 route, an app
  can keep the old address and miss the computer for up to 10 minutes. Restart
  the app to skip the wait.
- NekoBox tells apps apart by their Android user ID. Packages that share one ID
  count as one app, so listing one of them lets all of them in.
- An app belongs to one Tailcat profile. The editor refuses an app that another
  Tailcat profile lists. If two profiles list it anyway, NekoBox drops it from
  both and names the conflict.
- Tailcat needs VPN mode, since apps on the local proxy port cannot be told
  apart. In Proxy only mode the profile does not start. An app that Split
  tunneling keeps out of the VPN never reaches the computer, and the editor
  says so.
- Tailcat needs Android 10 or later. Older versions cannot tell which app owns
  a connection, so there the profile does not start.
- Each tunnel start fetches the relay list. NekoBox keeps no copy. When the
  list's host is unreachable, the profile shows Relay list unavailable and
  tries again with the next connection. The VPN and other apps keep working.
- A Tailcat profile cannot be the selected profile, a hop of a chain or a
  member of a group. It does not run beside a full custom configuration. Custom
  JSON on a rule that names it, or custom JSON that changes Tailcat's own
  rules, makes NekoBox refuse that rule or the whole configuration.
- One device key runs in one place at a time. When two profiles hold the same
  key, only the first runs. When a second device restores a backup with the
  key, the two devices keep cutting each other off. Create a new key on one of
  them.

## Size and cost

- The sidecar, `libtailcat.so`, adds 6 to 7 MiB to the download and about 16 to
  18 MiB to the installed app.
- Each running Tailcat profile is one extra process of about 27 MB of memory.
- With the tunnel up and no traffic, the sidecar sends about two packets a
  minute.
- Connections keep working while the phone dozes. When the phone switches
  between Wi-Fi and mobile data, the first new connection can fail and the
  next ones work. An open SSH session can survive the switch. Reconnect it if
  it stalls.

## Security and privacy

### The address

Anyone who has the address can connect, unless `--allow` names only your
devices. Without `--allow`, a stranger with the address reaches what the
computer serves:

- served ports: those ports;
- `ssh`: an SSH server that still asks for an authorized SSH key;
- `no-auth-ssh`: a shell;
- `exit-node`: the computer's network and all its local ports.

With `--allow`, the computer ignores other devices' handshakes, but the address
still reveals the computer's keys and relay. If it leaks, create a new server
key with `tailcat genkey --key=phone --force` and import the new address.

### What NekoBox stores

- The address, the device key and the app list live in the profile database
  only. Android's own backup leaves that database out.
- The sidecar gets them on standard input when it starts. They never appear in
  a file, a process argument, a log or telemetry. Telemetry names the profile
  type and nothing else. The row shows `server.tailcat`, never the address.
- After the VPN stops, only the profile database and the copies NekoBox keeps
  before a restore hold them on the device. See
  [Backups and exports](#backups-and-exports).

### No port for other apps

The sidecar takes app traffic only on a unix socket in NekoBox's private
directory. The socket is open to NekoBox alone, and the sidecar closes a
connection from any other Android user ID before it reads a byte. No TCP or
UDP port on the device accepts app traffic, so other apps cannot use the
sidecar to reach the computer. NekoBox keeps each socket of the tunnel itself
out of the VPN. When it cannot, the sidecar does not use that socket.

### The device key

NekoBox creates the key on the phone and keeps the private half in the profile.
The computer's `--allow` list names the public half. Without a key, the phone
gets a new identity at each start, which `--allow` cannot list.

- Shared links, QR codes and group exports carry the address only, never the
  key or the app list. NekoBox asks before it shares an address and marks the
  copy sensitive, so Android hides it in the clipboard preview.
- Imports and subscriptions never bring a key or apps. When a subscription
  update changes a profile's address, NekoBox clears the profile's apps and key
  and says so.
- A copy of a profile starts without a key and apps.

### Backups and exports

- The backup file, saved from the Backup screen, to WebDAV or through the local
  API, holds the address, the device key and the app list. The Backup screen
  encrypts it with a password unless you choose Export unencrypted; automatic
  backups are always encrypted; the local API's exports are not. Either way the
  file holds the key, so keep the password as safe as the file. A backup with a
  Tailcat profile has version 3 inside, which app versions without Tailcat
  refuse.
- Tailscale node state is not in any backup: after a restore, a Tailscale
  profile signs in again.
- When a restore brings device keys, NekoBox warns first. If the device the
  backup came from still runs those keys, create new ones.
- The copy NekoBox keeps before each restore holds them too, unencrypted. It
  stays in the app's private storage, outside Android's backup.
- An archived Tailcat profile, kept by an app version that could not read it,
  loses its key and apps in every backup, export and copy.
- NekoBox refuses to export a Tailcat profile as a configuration, since the
  configuration would carry the device key. It also refuses to export another
  profile's configuration while a routing rule sends traffic to a Tailcat
  profile.

### Relays

The default relay list comes from `tailcat.dev` and names Tailscale's relays.
The list's host and the relays see both devices' IP addresses, their public
keys, and the timing and volume of their traffic. They cannot read the traffic:
WireGuard encrypts it end to end, and the address's pre-shared key keeps a
relay from joining. A saved device key is a long-lived name for the phone at
the relays. To find a direct path, the phone and the computer tell each other
their public IP addresses and their addresses on local networks. To use your
own relay, run
`tailcat genkey --region=<host>` on the computer, or set Relay list URL in the
profile.

The relays' TLS name and WireGuard's UDP packets are easy to recognize. Tailcat
reaches your own computer. It does not hide traffic from network filters.

tailcat's own [security notes][tailcat-security] say the tool was designed for
use with oneself. Do not accept addresses from, or serve shells, writable
directories or exit nodes to, people you do not trust.

[tailcat-security]: https://github.com/tailscale/tailcat/blob/main/SECURITY.md
