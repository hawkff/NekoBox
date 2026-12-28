# Stored profile fixtures

Captured from the Java beans at commit `8ad8ac0`, with Kryo 5.6.2, before their Kotlin migration. All values are synthetic.

- `profiles.json` freezes 197 stored blobs, their decoded fields, and their canonical re-encoding. Cases cover all 23 concrete bean types, legacy version branches, V2Ray transports, and the version-zero ECH probe.
- `constructors.json` freezes nullable construction, initialized defaults, and public JVM field names and types.
- `subscription-share.hex` freezes the subscription share format.

Later storage versions extend these files by hand rather than by capture:

- `WireGuardBean-v3`, `WireGuardBean-v3-defaults`, `AmneziaWGBean-v1` and `AmneziaWGBean-v1-defaults` were written from the Kryo byte layout for the AllowedIPs, keepalive, extra peer, peer position, imported DNS and DNS override fields. A version whose new fields hold their defaults re-encodes in the previous version's layout, so the `-defaults` cases have the older `canonicalHex`. The captured WireGuard and AmneziaWG cases gained only the default values of those fields in `decoded`.
- `AmneziaWGBean-v2` (the AmneziaWG 3.1 fields) and `VMessBean-standard-v11-kcp` (the legacy mKCP checksum) were written the same way. Existing cases gained the defaults of those fields in `decoded`; profiles that leave them at their defaults keep their previous layout.
- `VMessBean-standard-v12-fragment` (TLS fragmentation per profile) was written the same way: `VMessBean-v0` at version 12, with the flag (`true`) after the mux settings and before the name. The cases and constructors of the four `StandardV2RayBean` classes gained `tlsFragment` at its default; profiles that do not fragment keep their previous layout.
- `VMessBean-standard-v13-certificate-checks` (Xray's pcs and vcn per profile) was written the same way: `VMessBean-standard-v12-fragment` at version 13, with the fragmentation flag followed by the pin string (64 ASCII characters, so Kryo's UTF-8 form after the flagged length varint `c1 01`) and the name string, before the name of the profile. The cases and constructors of the four `StandardV2RayBean` classes gained `pinnedPeerCertSha256` and `verifyPeerCertByName` at their defaults; profiles without checks keep their previous layout.
- `TrojanBean-standard-v14-engine` adds the engine choice before the password
  in `TrojanBean-defaults`. It sets the engine to `xray-only`, the password to
  `test`, fragmentation to off and certificate pins and names to empty strings.
  For gRPC, version 14 stores `grpcAuthority` and `grpcMultiMode` after the
  service name. The four standard classes include these fields and
  `proxyEngine` in constructor and decode tests. Profiles that leave all three
  fields at their defaults keep their previous layout.
- `TailcatBean-defaults` and `TailcatBean-v0` (version 0, the first Tailcat layout) were written the same way: version, address, device private key, derived public key, relay list URL, exit node flag, exit DNS, the app count as an int and one string per package name, then the common name and custom JSON fields. TailcatBean writes no server address or port. Address and keys are fictional; the address is long enough for the flagged length varint `df 01`.
- `SubscriptionBean`'s initialized default for `sendDeviceId` in `constructors.json` is `true`: new subscriptions send the device ID. No stored bytes changed; subscriptions keep their stored value, and those saved before version 5 still decode as `false`.
- `AnyTLSBean-v2-auto-ech` and `TuicBean-v3-auto-ech` use the default blobs
  with automatic ECH on. Before the common trailer, AnyTLS adds the switch
  (`01`), and TUIC adds the switch and an empty configuration (`01 81`).
  Older AnyTLS profiles infer the switch from the configuration. Older TUIC
  profiles default to off. Their stored and canonical bytes did not change.

Tests must consume these bytes, not generate replacements from the implementation under test. A changed fixture requires an explicit storage-format migration review.
