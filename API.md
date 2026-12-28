# Local API

The app provides a versioned HTTP API for local automation. While enabled, it listens on a loopback port, independently of the VPN. Turning it on in the app gives it a new token and a random port between 20000 and 60000, so a probe of one fixed port cannot find it. The Python client below keeps a stored token and port when it enables the API again; `--rotate` replaces the token. It is off by default.

The token grants administrative access to the app, including credential exports, backup restoration and approval of installed plugin signers. Keep it out of source control, shell history and shared logs. Disable the API or replace its token to revoke access. An operation accepted before revocation may finish.

## Enable access

For a release build, open Local API in the navigation drawer, turn on Local API, and copy the token. The screen shows the port. A copied token leaves the clipboard after a minute if it is still there. The ongoing notification has a Disable API action.

For an installed debug build with authorized ADB access, the Python client enrolls the app without screen taps:

```sh
python3 scripts/app-api.py --serial DEVICE_SERIAL enable
python3 scripts/app-api.py call app.status
python3 scripts/app-api.py call api.describe
python3 scripts/app-api.py call api.openapi > openapi.json
```

The client requires Python 3.9 or later and `adb`. `--package` defaults to `xyz.nekobyte.nekobox.debug`. It writes only the app's private `no_backup/local-api.json`, launches `MainActivity`, and creates an ADB port forward on a free host port. Repeated enrollment reuses a matching forward, including during token rotation. It does not install, uninstall, clear data, stop the VPN or grant Android permissions.

The client saves the forwarded port and token in `~/.config/nekobox/api.json` with mode `0600`. Use a different `--state` path for each device. The app keeps its API credentials outside Android backups and its own exported backups.

```sh
python3 scripts/app-api.py --serial DEVICE_SERIAL enable --rotate
python3 scripts/app-api.py --serial DEVICE_SERIAL disable
```

Disabling also removes matching saved host credentials and an owned ADB forward when the device configuration is missing. If an existing configuration cannot be read, the client preserves saved access and reports an error. Legacy state without a recorded forward destination leaves that unverified listener in place with a warning.

Release builds do not permit `run-as`. After enabling the API in the app, use an explicit forward to the port the screen shows, such as `adb -s DEVICE_SERIAL forward tcp:19091 tcp:DEVICE_PORT`, then connect to `http://127.0.0.1:19091` with the copied token. A client state file can contain `{"port":19091,"token":"YOUR_TOKEN"}` for HTTP-only use. Keep that file private.

## Requests and results

Send commands as `POST /v1/<command>` with an object body, `Content-Type: application/json`, and `Authorization: Bearer <token>`. `GET /v1` returns the command catalog. Authentication applies to discovery too.

Successful command responses contain `result`. Application failures contain `error` with a stable `code` and an optional explanation. Both use HTTP 200. Transport failures use HTTP 400, 401, 403, 404, 413, 415, 500 or 503. Check the envelope, not just the status code.

```json
{"result":{"selectedProfileId":12}}
```

```json
{"error":{"code":"confirmation_required","message":"Repeat with confirm=true to authorize this change"}}
```

`api.describe` lists the accepted arguments and input schema for each command. `api.openapi` generates an OpenAPI 3.1 document from the same registry. Unknown arguments, wrong primitive types and unknown writable fields fail before changes are applied. IDs are JSON integers except job and recovery IDs, which are strings.

Requests are limited to 2 MiB, 64 nesting levels and 100,000 JSON tokens. Responses are limited to 16 MiB. Browser requests and non-loopback Host headers are refused. The API does not support CORS, cookies, redirects or tokens in URLs. Use the literal address `127.0.0.1`.

Commands execute one at a time. HTTP 503 with `error.code: busy` and `Retry-After: 1` means the request was not dispatched because another command was executing. You can retry after that delay. An HTTP 200 `busy` error means another command or background job is still running, including a command accepted before token rotation. Wait before retrying, or poll the job when one exists.

Long operations return a `jobId`; poll `jobs.get`, or use:

```sh
python3 scripts/app-api.py wait JOB_ID
```

The app retains the latest 16 jobs until the API service stops. During a job, status reads, service shutdown and Tailscale cancellation/closure remain available. Other commands report `busy`. Jobs have `running`, `succeeded`, `failed` or `cancelled` states. Do not retry a mutation after a connection failure without first checking the app's state.

## Command coverage

| Area | Commands |
| --- | --- |
| Discovery and lifecycle | `api.describe`, `api.openapi`, `app.status`, `app.restart`, `permissions.get`, `jobs.get` |
| Protocol profiles | `profiles.types`, `profiles.list`, `profiles.get`, `profiles.create`, `profiles.update`, `profiles.clone`, `profiles.import`, `profiles.export`, `profiles.select`, `profiles.delete`, `profiles.reorder`, `profiles.test` |
| Groups and subscriptions | `groups.list`, `groups.get`, `groups.create`, `groups.update`, `groups.delete`, `groups.reorder`, `subscriptions.describe`, `subscriptions.update` |
| VPN and proxy service | `service.start`, `service.stop`, `service.reload`, `service.traffic`, `service.connections`, `service.resetconnections`, `service.test` |
| Routing rules | `rules.list`, `rules.create`, `rules.update`, `rules.delete`, `rules.reorder` |
| Saved routing profiles | `routing.list`, `routing.save`, `routing.select`, `routing.rename`, `routing.delete`, `routing.export`, `routing.import` |
| Settings and split tunneling | `settings.describe`, `settings.get`, `settings.set`, `apps.list` |
| Network automation and location | `automation.get`, `automation.set`, `location.clear` |
| Tailscale and WireGuard | `tailscale.running`, `tailscale.open`, `tailscale.status`, `tailscale.close`, `tailscale.ping`, `tailscale.exit`, `tailscale.result`, `tailscale.cancel`, `wireguard.status` |
| Rule set databases (.db) | `assets.list`, `assets.import`, `assets.download`, `assets.delete` |
| Backups | `backup.export`, `backup.inspect`, `backup.restore`, `backup.recoveries`, `backup.recovery` |
| WebDAV | `webdav.list`, `webdav.upload`, `webdav.download` |
| Sharing and diagnostics | `sharing.get`, `sharing.rotate`, `diagnostics.stun`, `diagnostics.icmp`, `logs.read`, `logs.clear` |
| Plugin trust | `plugins.inspect`, `plugins.approve` |
| App screens | `ui.status`, `ui.navigate`, `ui.recreate` |

### Profiles and groups

`profiles.types` describes the persisted fields for every protocol in the app's registry. Use its numeric `type` and field schema for creation. VMess/VLESS use the same switch as the profile editor. New Hysteria profiles must use version 2. Transient runtime fields, database identities and traffic counters are not writable configuration.

`profiles.list` returns metadata without protocol credentials. Its optional `groupId`, `offset` and `limit` arguments support pagination; the default limit is 200 and the maximum is 1,000. `profiles.get` includes the configuration only with `includeSecrets: true`. Profile exports and backup exports require that flag too.

`profiles.export` with `format: "config"` refuses a Tailcat profile with
`invalid_parameters`, because the configuration would carry the device key. For
any other profile it fails with `operation_failed` while a routing rule sends
traffic to a Tailcat profile. The `link` format of a Tailcat profile is its
address, without the device key or the app list.

Saved Hysteria 1 profiles report `canBuild: false`. You can read their configuration with `includeSecrets: true` and export their share links or backups. Creation, editing, cloning, selection, and connection attempts are not supported. Hysteria 2 requires a compatible server; changing a version field cannot upgrade a Hysteria 1 server.

Create a group, then use the returned ID to create a profile. Supply JSON through files or stdin rather than putting credentials in command arguments:

```sh
printf '%s' '{"name":"Local profiles"}' |
  python3 scripts/app-api.py call groups.create --input -
```

Example profile creation body, with `groupId` replaced by that result:

```json
{
  "groupId": 1,
  "type": 0,
  "configuration": {
    "name": "Example SOCKS proxy",
    "serverAddress": "192.0.2.1",
    "serverPort": 1080
  }
}
```

`profiles.update` patches `configuration`; it does not replace the profile's
identity or counters. `profiles.import` accepts share-link text and imports
into a basic group. A partial import can include a `reasons` array of
messages explaining why some links failed. If no link imports, the error
includes the first available reason. Messages omit link values.

If a restore deletes the group or changes its type before the profiles are
written, the import returns `not_found` or `conflict` and adds nothing.
`profiles.clone` also requires a basic target group. Reorder commands
require a complete, duplicate-free list of the current IDs.

To create a subscription, supply a `subscription` object to `groups.create`. Use `subscriptions.describe` for its field types. Provider metadata is read-only; the writable fields cover the URL, approved backup URLs, response format, filtering, DNS resolution, automatic updates, User-Agent and device-ID transmission. `subscriptions.update` runs without app dialogs. A warning that needs approval returns `confirmation_required`; `confirm: true` authorizes the update warnings.

Profile and group deletion requires `confirm: true` and a stopped service. The API refuses to delete profiles referenced by chains, groups, routing rules or network automation. It also protects the default group.

### Service and protocol diagnostics

`app.status.dnsMode` is `PROFILE`, `DNS_ONLY` or `FULL_LOCAL`. The latter two
run without a proxy and send ordinary traffic directly. Check this field
before starting the service. `dnsFiltering` reports the saved setting, not a
live check. A local session has no current profile. `selectedProfileId` stays
available for the next profile connection.

In profile mode, `service.start` accepts an optional profile `id`.
`profiles.select` changes the saved selection. Use `apply: true` to switch the
running profile. In local modes, omit `id` from `service.start` and
`service.reload`. The API cannot switch DNS modes, accept a kill switch
exception or read query history.

Start, stop and reload return acceptance, not completion. Poll
`app.status.serviceState`. Wait for a known state if it returns `Idle`.

Use `service.test` for the running configuration, and `profiles.test` for a saved profile through the app's existing isolated probe implementation. Both return jobs. `service.traffic` reports the latest traffic sample; it is empty before the first sample and while the service is not connected.

For Tailscale, open a session with `tailscale.open` and poll `tailscale.status`. `check: true` permits a managed check of a stopped profile. Peer probes and exit-node changes return request IDs for `tailscale.result`. Exit changes require the exact `expectedSavedSelection` and `confirm: true`. Close sessions when finished. The API permits two sessions, admits at most four in-flight requests per session, and retains up to 64 requests. Peer IDs are limited to 256 UTF-16 code units and exit-selection baselines to 4096. Closing a session discards its requests. Login URLs remain data. The API does not open them.

Requests for a `closed` or `error` session fail with `session_closed`. If the session closes or a result does not arrive within 60 seconds, `tailscale.result` returns `done: true`, `state: "unavailable"` and an `errorCode`. On timeout the API also requests cancellation. An unavailable result does not prove that an exit-node change was rolled back; refresh the node status before retrying. A late authoritative result can replace the unavailable reply, but late progress cannot return it to pending.

### Settings, routing and screens

Set `proxyEngine` to `sing-box` (default), `auto`, `xray` (prefer Xray) or
`xray-only`. The strict mode covers VLESS, VMess and Trojan. The same field
on one of those profiles overrides the app setting. An empty profile value
inherits the app setting.

`settings.describe` lists writable settings with their storage types and choices. Several numeric preference values, including ports and enum selections, use strings because the existing preference store does. `settings.set` accepts a `values` object and validates the whole patch before writing. Internal state and plugin approval keys are not generic writable settings.

Split tunneling is three settings: `proxyApps` turns it on or off, `bypassMode` true leaves the listed apps out of the VPN and false sends only them through it, and `individual` lists the package names, one per line. `apps.list` names the installed packages. `ui.navigate` to `apps` opens the Split tunneling screen without turning split tunneling on.

The API requires confirmation before enabling LAN sharing, insecure TLS options, trust in certificates installed in Android Settings, unauthenticated system HTTP proxying or mock location, and before setting a non-blank `globalCustomConfig`, which can replace every certificate the core trusts. Android permissions remain necessary. `sharing.get` reveals the shared proxy credential only with `includeSecrets: true`; `sharing.rotate` changes that credential and requires a subsequent reload.

Settings and routing changes report whether a reload or restart is needed. Use `service.reload` to apply core configuration, `ui.recreate` for appearance, or `app.restart` for process-level settings such as logging and `trustUserCertificates`. Restart requires `confirm: true` and a stopped service. Changes to `hideFromRecentApps` take effect at once for both true and false.

`rules.create` and `rules.update` refuse an enabled rule that the core would refuse to start with, and say why: a port that is not a number or a range, a downloaded list without `rssite:` or `rsip:` and a link, an address list that is not a country code, a broken pattern or address, a site list the bundled lists lack, or rule DNS the rule can't use. A disabled rule is stored as given and checked when it is turned on. `rules.update` reads, patches and writes the rule in one transaction; a rule a restore removed returns `not_found`.

Use `automation.set` to replace the network-rule list. Each rule has `kind`, `action`, and optional `ssid` and `profileId`. Kinds are `MOBILE`, `WIFI`, `SSID` and `ETHERNET`; actions are `CONNECT` and `DISCONNECT`. Enable or disable automation through `settings.set`.

`ui.status` lists the available screen names. `ui.navigate` accepts one of those
names. `backup` opens the Backup screen. `diagnostics` opens Diagnostics, as
`tools` still does. `connections` and `logs` open screens inside Diagnostics, so
Back returns to it. `routes` opens the rules in Routing, a drawer destination.
`routing` opens Routing profiles. `dns` opens DNS and `firewall` opens Firewall.
Launch the main activity first if the API reports `ui_unavailable`. Screen
navigation never opens a browser.

### Rule sets, backups and external services

`assets.import` takes a basename ending in `.db` and base64 content up to 1,500,000 decoded bytes. `assets.download` accepts an HTTPS URL and required SHA-256 checksum, with a 256 MiB download limit. Both replace files atomically, after validation. Replacing an existing rule set requires confirmation. The bundled `geoip.db` and `geosite.db` cannot be deleted through this API.

`backup.inspect` validates backup sections without writing. It and
`backup.restore` accept versions 2, 3, 5 and 6 as integers. Exports use
version 6 for native Xray profiles, engine overrides, custom gRPC settings
or the Xray-only default. Otherwise they use version 5 for advanced group
policies, version 3 for Tailcat profiles and version 2 for everything else.
Older apps refuse backups with settings they cannot enforce. Version 4 is
the encrypted envelope. Restore it in the app: the API takes no passwords
and returns `invalid_parameters` for encrypted backups. API exports and
uploads are unencrypted and require `includeSecrets`.

`backup.restore` checks every Tailcat profile as an import does and derives its
public key again. It requires explicit `profiles`, `rules` and `settings`
booleans, `confirm: true`, and a stopped service. It decodes the selected
sections before mutation, then writes a private copy of all profiles, rules and
settings, reads it back and decodes it, and only then replaces the selected
sections. It never imports plugin signer approvals and keeps this device's own.

Read the returned `recoveryId` through `backup.recovery` with
`includeSecrets: true`; to go back, pass that content to `backup.restore` with
the sections you choose. `backup.recoveries` lists the copies, newest first. The
Backup screen makes the same copies and lists them too. Copies contain
credentials and stay in the app's private non-backup directory; after a restore
that succeeds only the newest three stay, and a restore whose data has not
changed since the newest copy reuses that copy. The copy is kept only once the
restore passes its last check before writing.

A restore is refused before any change when the current data, or the data it
could leave, would exceed 47 MiB, 1 MiB under the 48 MiB a copy may take;
imported backups stay limited to 16 MiB. `backup.recovery` reads copies up to 16
MiB; restore a larger one from the Backup screen.

The copy is read, written, verified and published inside the same database
transaction that replaces the sections, so a change made meanwhile, through the
API or in the app, is either in the copy or lands on top of the restored data.
Settings live in a separate database file and commit just before profiles and
rules; a crash between the two commits can leave new settings with the old
profiles, and the copy restores either part.

Copies are compared byte for byte, and the oldest is pruned only after a restore
replaced its sections: a restore that fails or is refused keeps every older
copy, so there can be more than three until the next restore succeeds. A restore
holding Tailscale profiles that this device does not keep unchanged gives them
new identity markers on each attempt, so each failed attempt adds a copy.

A copy holds all sections, so it can exceed the 2 MiB request limit even when
you restore one section from it; restore such a copy from the Backup screen,
which lists the same copies. A failure after the first replaced section returns
`restore_failed` with the copy's id. After a restore from the Backup screen the
app restarts, and `backup.restore` returns `restart_pending` until it has.

WebDAV commands use the saved WebDAV settings, read once per command, require HTTPS and refuse redirects. The folder is created on first use; nothing is ever deleted on the server. `webdav.list` returns backup names newest first, encrypted `.json` backups from the app included. Upload requires both confirmation and explicit secret access and writes an unencrypted ZIP. Download returns backup content as a job result; it does not restore it. An encrypted backup comes back as its version 4 envelope. A job result has to fit the 16 MiB response limit: a larger backup fails with `too_large`; download and restore it in the app. Pass the downloaded content to `backup.inspect` before any explicit restore.

Automatic backups and the backup password are app-only. The password, the key derived from it, the wrapped device key and the backup folder are not settings and are in no export, as the API token is not.

`plugins.inspect` returns the current rejected package identities and signing fingerprints for a known plugin. Approval requires confirmation and an exact match to one unambiguous installed plugin. The API cannot install an APK or write arbitrary trust entries.

## Android permission boundaries

The API does not grant VPN consent, location permissions, mock-location authorization, always-on VPN or lockdown settings. `permissions.get` reports these conditions without showing dialogs or taking over another VPN. A missing permission returns `permission_required`. Android may also refuse a service start while the app is in the background; bring the main activity forward through ADB before retrying.

Camera capture, the Android document picker, package installation and external account login remain platform interactions. Use profile text import, JSON backups and asset upload/download instead of camera or file-picker interaction. There is no factory-reset or arbitrary shell/file-access command.

## Exercising the API

The client has a read-only smoke check:

```sh
python3 scripts/app-api.py smoke
```

On a disposable test install with the VPN stopped, `smoke --mutate` creates a uniquely named group, profile and routing rule, checks edits and credential redaction, then removes only those fixtures. It refuses to stop a running VPN. Run mutation checks only on disposable test installs. A failure can leave its named fixtures for inspection; it never clears app data.

The automated suite covers the HTTP authentication and browser boundaries, request limits, command input contracts, protocol field round-trips, handler CRUD, settings validation, recovery backups, WebDAV parsing and the Python client. The device scenario uses a disposable Android emulator for HTTP authentication and profile CRUD. Hardware-dependent VPN behavior and live external accounts require separate integration environments.
