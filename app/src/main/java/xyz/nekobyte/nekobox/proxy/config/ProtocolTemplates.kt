package xyz.nekobyte.nekobox.proxy.config

internal enum class ProtocolTemplate(val title: String, val singBoxType: String?) {
    OPENVPN("OpenVPN", "openvpn-client"),
    OPENCONNECT("OpenConnect", "openconnect"),
    IKEV2("IKEv2", "ikev2-client"),
    SSTP("SSTP", "sstp-client"),
    TRUSTTUNNEL("TrustTunnel", "trusttunnel"),
    MASQUE("MASQUE CONNECT-IP", "masque-client"),
    WARP("WARP MASQUE", "masque"),
    XRAY_VLESS("Xray VLESS", null),
    ;

    val kind get() = if (this == XRAY_VLESS) 2 else 1

    val json: String
        get() = when (this) {
            OPENVPN ->
                """
                {
                  "type": "$singBoxType",
                  "server": "vpn.example.invalid",
                  "server_port": 1194,
                  "network": "udp",
                  "username": "example-user",
                  "password": "example-password",
                  "tls": {
                    "peer_fingerprint": ["00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"]
                  }
                }
            """

            OPENCONNECT ->
                """
                {
                  "type": "$singBoxType",
                  "server": "vpn.example.invalid",
                  "flavor": "fortinet",
                  "username": "example-user",
                  "password": "example-password"
                }
            """

            IKEV2 ->
                """
                {
                  "type": "$singBoxType",
                  "server": "vpn.example.invalid",
                  "server_port": 500,
                  "remote_id": "vpn.example.invalid",
                  "username": "example-user",
                  "password": "example-password"
                }
            """

            SSTP, TRUSTTUNNEL ->
                """
                {
                  "type": "$singBoxType",
                  "server": "vpn.example.invalid",
                  "server_port": 443,
                  "username": "example-user",
                  "password": "example-password",
                  "tls": { "enabled": true }
                }
            """

            MASQUE ->
                """
                {
                  "type": "$singBoxType",
                  "server": "vpn.example.invalid",
                  "server_port": 443,
                  "protocol": "connect-ip",
                  "version": 3,
                  "path": "/.well-known/masque/ip/*/*/",
                  "username": "example-user",
                  "password": "example-password",
                  "tls": { "enabled": true }
                }
            """

            WARP ->
                """
                {
                  "type": "$singBoxType",
                  "server": "warp.example.invalid",
                  "server_port": 443,
                  "address": ["192.0.2.1/32"],
                  "private_key": "BASE64_P256_PRIVATE_KEY_DER",
                  "peer_public_key": "BASE64_PEER_PUBLIC_KEY_DER",
                  "tls": { "enabled": true, "server_name": "warp.example.invalid" }
                }
            """

            XRAY_VLESS ->
                """
                {
                  "protocol": "vless",
                  "settings": {
                    "address": "proxy.example.invalid",
                    "port": 443,
                    "id": "00000000-0000-4000-8000-000000000001",
                    "encryption": "none"
                  },
                  "streamSettings": {
                    "network": "tcp",
                    "security": "tls",
                    "tlsSettings": { "serverName": "proxy.example.invalid" }
                  }
                }
            """
        }.trimIndent()
}
