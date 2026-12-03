package xyz.nekobyte.nekobox

const val CONNECTION_TEST_URL = "http://www.gstatic.com/generate_204"

object Key {

    const val DB_PUBLIC = "settings.db"
    const val DB_PROFILE = "profiles.db"

    const val PERSIST_ACROSS_REBOOT = "isAutoConnect"

    const val HELP_TO_IMPROVE = "helpToImprove"
    const val CHECK_UPDATES = "checkUpdates"

    // The newest release found newer than this build, and the release Home's banner was dismissed for: records of this
    // device, kept out of backups.
    const val UPDATE_AVAILABLE = "updateAvailable"
    const val UPDATE_DISMISSED = "updateDismissed"
    const val UPDATE_NOTIFIED = "updateNotified"
    const val FAVORITE_PROFILES = "favoriteProfiles"

    // Whether lists show their Recent, a preference that backups keep; and what was picked from each lately, a record of
    // this device that they leave out.
    const val RECENTS = "recents"
    const val RECENT_PICKS = "recentPicks"
    const val CLEAR_CACHE = "clearCache"
    const val PROTECTION_ALWAYS_ON = "protectionAlwaysOn"
    const val PROTECTION_LOCKDOWN = "protectionLockdown"
    const val PROTECTION_BATTERY = "protectionBattery"
    const val KILL_SWITCH = "killSwitch"
    const val WEBRTC_LEAK_PROTECTION = "webrtcLeakProtection"
    const val GPS_SPOOFING = "gpsSpoofing"
    const val GPS_COORDINATES = "gpsCoordinates"
    const val GPS_LOOKUP_URL = "gpsLookupUrl"
    const val GPS_SPOOFING_REMOVE = "gpsSpoofingRemove"
    const val PLUGIN_SIGNER_APPROVALS = "pluginSignerApprovals"

    // What server names last resolved to: a cache of this device, kept out of backups.
    const val SERVER_ADDRESSES = "serverAddresses"

    // The list open on the Proxies screen, and the address each checked proxy left from; the second is a
    // measurement of this device, kept out of backups.
    const val PROXY_LIST = "proxyList"
    const val PROXY_EXITS = "proxyExits"

    const val APP_THEME = "appTheme"
    const val NIGHT_THEME = "nightTheme"
    const val LIQUID_GLASS = "liquidGlass"

    // Liquid glass style, stored as the picker's value: the tint in % (50 = as tuned) and the in-app blur in dp.
    const val GLASS_OPACITY = "glassOpacity"
    const val GLASS_BLUR = "glassBlur"

    // Where dynamic color exists: accents follow the wallpaper on every theme.
    const val MATERIAL_YOU = "materialYou"

    // Android 12 and later: the widgets take the wallpaper's colors instead of the app's palette.
    const val WIDGET_MATERIAL_YOU = "widgetMaterialYou"

    // Remembers the user's night-mode setting before a dark-only theme (Dracula
    // or Dark High Contrast) forced it on, so it can be restored when switching
    // to another theme. Storage key kept as "nightThemeBeforeDracula" for
    // backward compatibility with previously persisted values.
    const val NIGHT_THEME_BEFORE_DRACULA = "nightThemeBeforeDracula"
    const val APP_LANGUAGE = "appLanguage"
    const val SERVICE_MODE = "serviceMode"
    const val MODE_VPN = "vpn"
    const val MODE_PROXY = "proxy"

    const val GLOBAL_CUSTOM_CONFIG = "globalCustomConfig"

    const val REMOTE_DNS = "remoteDns"
    const val DIRECT_DNS = "directDns"
    const val ENABLE_DNS_ROUTING = "enableDnsRouting"
    const val ENABLE_FAKEDNS = "enableFakeDns"

    const val IPV6_MODE = "ipv6Mode"

    const val PROXY_APPS = "proxyApps"
    const val BYPASS_MODE = "bypassMode"
    const val INDIVIDUAL = "individual"
    const val METERED_NETWORK = "meteredNetwork"

    const val TRAFFIC_SNIFFING = "trafficSniffing"
    const val RESOLVE_DESTINATION = "resolveDestination"

    const val BYPASS_LAN = "bypassLan"
    const val BYPASS_LAN_IN_CORE = "bypassLanInCore"

    const val MIXED_PORT = "mixedPort"
    const val MIXED_USERNAME = "neko" // username presented to the authed mixed inbound
    const val SHARE_SECRET = "shareSecret" // storage key for the credential handed to other devices
    const val SHARE_USERNAME = "share" // username other devices present to the shared inbound
    const val ALLOW_ACCESS = "allowAccess"
    const val REQUIRE_PROXY_IN_VPN = "requireProxyInVPN" // keep local mixed inbound open in VPN mode
    const val PROXY_MODE_INBOUND_AUTH = "proxyModeInboundAuth" // authenticate loopback inbound in Proxy mode
    const val SPEED_INTERVAL = "speedInterval"
    const val SHOW_DIRECT_SPEED = "showDirectSpeed"

    const val APPEND_HTTP_PROXY = "appendHttpProxy"
    const val HTTP_PROXY_BYPASS = "httpProxyBypass"
    const val DNS_HOSTS = "dnsHosts"

    const val CONNECTION_TEST_URL = "connectionTestURL"
    const val CONNECTION_TEST_TIMEOUT = "connectionTestTimeout"

    const val NETWORK_CHANGE_RESET_CONNECTIONS = "networkChangeResetConnections"
    const val WAKE_RESET_CONNECTIONS = "wakeResetConnections"
    const val RULES_PROVIDER = "rulesProvider"
    const val LOG_LEVEL = "logLevel"
    const val LOG_BUF_SIZE = "logBufSize"
    const val MTU = "mtu"
    const val ALWAYS_SHOW_ADDRESS = "alwaysShowAddress"

    const val RULES_GEOSITE_URL = "rulesGeositeUrl"
    const val RULES_GEOIP_URL = "rulesGeoipUrl"
    const val ROUTING_PROFILES = "routingProfiles"
    const val ROUTING_PROFILE_ACTIVE = "routingProfileActive"
    const val ROUTING_PROFILE_OWN = "routingProfileOwn"
    const val NETWORK_AUTOMATION = "networkAutomation"
    const val NETWORK_AUTOMATION_RULES = "networkAutomationRules"
    const val NETWORK_AUTOMATION_PAUSED = "networkAutomationPaused"
    const val NETWORK_AUTOMATION_BLOCKED = "networkAutomationBlocked"
    const val CONNECTION_DIAGNOSTICS = "connectionDiagnostics"
    const val RULES_UPDATE_INTERVAL = "rulesUpdateInterval"

    // Protocol Settings
    const val GLOBAL_ALLOW_INSECURE = "globalAllowInsecure"

    const val ACQUIRE_WAKE_LOCK = "acquireWakeLock"
    const val HIDE_FROM_RECENT_APPS = "hideFromRecentApps"
    const val SHOW_BOTTOM_BAR = "showBottomBar"
    const val CONFIRM_PROFILE_DELETE = "confirmProfileDelete"
    const val ASK_FOR_BACKGROUND_USE = "askForBackgroundUse"
    const val NEBULA_ENABLED = "nebulaEnabled"
    const val NEBULA_CONFIG = "nebulaConfig"
    const val GROUP_LAYOUT_MODE = "groupLayoutMode"
    const val FAVORITES_LAYOUT_MODE = "favoritesLayoutMode"
    const val PROFILE_SECTIONS = "profileSections"
    const val FOLDED_SECTIONS = "foldedSections"

    const val ALLOW_INSECURE_ON_REQUEST = "allowInsecureOnRequest"

    const val TUN_IMPLEMENTATION = "tunImplementation"
    const val PROFILE_TRAFFIC_STATISTICS = "profileTrafficStatistics"

    const val PROFILE_DIRTY = "profileDirty"
    const val PROFILE_ID = "profileId"
    const val PROFILE_NAME = "profileName"
    const val PROFILE_GROUP = "profileGroup"
    const val PROFILE_CURRENT = "profileCurrent"

    const val SERVER_ADDRESS = "serverAddress"
    const val SERVER_PORT = "serverPort"
    const val SERVER_USERNAME = "serverUsername"
    const val SERVER_PASSWORD = "serverPassword"
    const val SERVER_METHOD = "serverMethod"
    const val SERVER_PASSWORD1 = "serverPassword1"

    const val PROTOCOL_VERSION = "protocolVersion"

    const val SERVER_PROTOCOL = "serverProtocol"
    const val SERVER_OBFS = "serverObfs"

    const val SERVER_PROTOCOL_PARAM = "serverProtocolParam"
    const val SERVER_OBFS_PARAM = "serverObfsParam"

    const val SERVER_SNI = "serverSNI"
    const val SERVER_ALPN = "serverALPN"
    const val SERVER_CERTIFICATES = "serverCertificates"
    const val SERVER_MTU = "serverMTU"

    const val SERVER_CONFIG = "serverConfig"
    const val SERVER_CUSTOM = "serverCustom"
    const val SERVER_CUSTOM_OUTBOUND = "serverCustomOutbound"

    const val SERVER_SECURITY_CATEGORY = "serverSecurityCategory"
    const val SERVER_TLS_CAMOUFLAGE_CATEGORY = "serverTlsCamouflageCategory"
    const val SERVER_ECH_CATEORY = "serverECHCategory"
    const val SERVER_WS_CATEGORY = "serverWsCategory"
    const val SERVER_HEADERS = "serverHeaders"
    const val SERVER_ALLOW_INSECURE = "serverAllowInsecure"

    const val SERVER_AUTH_TYPE = "serverAuthType"
    const val SERVER_UPLOAD_SPEED = "serverUploadSpeed"
    const val SERVER_DOWNLOAD_SPEED = "serverDownloadSpeed"
    const val SERVER_HOP_INTERVAL = "hopInterval"

    const val SERVER_HY2_OBFS_TYPE = "serverHy2ObfsType"
    const val SERVER_HY2_GECKO_MIN_PACKET = "serverHy2GeckoMinPacket"
    const val SERVER_HY2_GECKO_MAX_PACKET = "serverHy2GeckoMaxPacket"
    const val SERVER_HY2_ECH_ENABLED = "serverHy2EchEnabled"
    const val SERVER_HY2_ECH_CONFIG = "serverHy2EchConfig"

    const val SERVER_PRIVATE_KEY = "serverPrivateKey"
    const val SERVER_INSECURE_CONCURRENCY = "serverInsecureConcurrency"

    const val SERVER_UDP_RELAY_MODE = "serverUDPRelayMode"
    const val SERVER_CONGESTION_CONTROLLER = "serverCongestionController"
    const val SERVER_DISABLE_SNI = "serverDisableSNI"
    const val SERVER_REDUCE_RTT = "serverReduceRTT"

    const val SERVER_USER_ID = "serverUserId"
    const val SERVER_PINNED_CERT_CHAIN_SHA256 = "serverPinnedCertChainSha256"

    const val ROUTE_PACKAGES = "routePackages"

    const val GROUP_NAME = "groupName"
    const val GROUP_TYPE = "groupType"
    const val GROUP_ORDER = "groupOrder"
    const val GROUP_IS_SELECTOR = "groupIsSelector"
    const val GROUP_AUTO_SELECT = "groupAutoSelect"
    const val GROUP_FRONT_PROXY = "groupFrontProxy"
    const val GROUP_LANDING_PROXY = "groupLandingProxy"

    const val SUBSCRIPTION_LINK = "subscriptionLink"
    const val SUBSCRIPTION_FORMAT = "subscriptionFormat"
    const val SUBSCRIPTION_IMPORT_WARNING = "subscriptionImportWarning"
    const val SUBSCRIPTION_BACKUP_LINKS = "subscriptionBackupLinks"
    const val SUBSCRIPTION_FORCE_RESOLVE = "subscriptionForceResolve"
    const val SUBSCRIPTION_DEDUPLICATION = "subscriptionDeduplication"
    const val SUBSCRIPTION_UPDATE_WHEN_CONNECTED_ONLY = "subscriptionUpdateWhenConnectedOnly"
    const val SUBSCRIPTION_USER_AGENT = "subscriptionUserAgent"
    const val SUBSCRIPTION_SEND_DEVICE_ID = "subscriptionSendDeviceId"
    const val SUBSCRIPTION_DEVICE_ID = "subscriptionDeviceId"
    const val SUBSCRIPTION_AUTO_UPDATE = "subscriptionAutoUpdate"
    const val SUBSCRIPTION_AUTO_UPDATE_DELAY = "subscriptionAutoUpdateDelay"
    const val SUBSCRIPTION_FILTER_MODE = "subscriptionFilterMode"
    const val SUBSCRIPTION_FILTER_REGEX = "subscriptionFilterRegex"
    const val SUBSCRIPTION_CUSTOM_DNS = "subscriptionCustomDns"

    //

    const val APP_TLS_VERSION = "appTLSVersion"

    const val ENABLE_TLS_FRAGMENT = "enableTLSFragment"
    const val TRUST_USER_CERTIFICATES = "trustUserCertificates"

    const val WEBDAV_SERVER = "webdavServer"
    const val WEBDAV_USERNAME = "webdavUsername"
    const val WEBDAV_PASSWORD = "webdavPassword"
    const val WEBDAV_PATH = "webdavPath"

    const val GLOBAL_MODE = "globalMode"
}

object TunImplementation {
    const val GVISOR = 0
    const val SYSTEM = 1
    const val MIXED = 2
}

object IPv6Mode {
    const val DISABLE = 0
    const val ENABLE = 1
    const val PREFER = 2
    const val ONLY = 3
}

object GroupType {
    const val BASIC = 0
    const val SUBSCRIPTION = 1

    // A list of proxies kept on the Proxies screen, apart from Home and Groups.
    const val PROXIES = 2
}

object GroupOrder {
    const val ORIGIN = 0
    const val BY_NAME = 1
    const val BY_DELAY = 2
}

/** How Home lays out a group's profiles. */
object GroupLayout {
    const val CARDS = 0
    const val TWO_COLUMNS = 1

    // One line per profile, with its actions under ⋮.
    const val COMPACT = 2
}

object SubscriptionFilterMode {
    const val DISABLED = 0
    const val INCLUDE = 1
    const val EXCLUDE = 2
}

/** What the core does with the site name it reads from a connection's first bytes (TLS, HTTP, QUIC and others). */
object TrafficSniffing {
    /** Not read: domain rules match only names already known, from FakeDNS or a proxy client that sends them. */
    const val OFF = 0

    /** Read for routing: domain rules match it, and the connection keeps the address the app dialed. */
    const val ROUTING = 1

    /** Read for routing and connecting: the outbound dials the name, so a proxy server resolves it, unless resolve destination resolves it on the device first. */
    const val CONNECT_BY_NAME = 2
}

object Action {
    const val SERVICE = "xyz.nekobyte.nekobox.SERVICE"
    const val CLOSE = "xyz.nekobyte.nekobox.CLOSE"
    const val RELOAD = "xyz.nekobyte.nekobox.RELOAD"

    // A Tailcat profile was deleted or its settings changed: a running VPN reloads (reloadsForTailcatChange).
    const val TAILCAT_CHANGED = "xyz.nekobyte.nekobox.TAILCAT_CHANGED"

    // Optional Long extra carrying the freshly-selected profile id across the start/reload IPC,
    // so the :bg process does not depend on the UI's async write-through DB commit having landed
    // (see RoomPreferenceDataStore cached mode). -1 / absent => read selectedProxy from the store.
    const val EXTRA_PROFILE_ID = "xyz.nekobyte.nekobox.EXTRA_PROFILE_ID"

    // Boolean extra on CLOSE and on service starts: network automation or a boot start sent it,
    // not the user.
    const val EXTRA_AUTOMATED = "xyz.nekobyte.nekobox.EXTRA_AUTOMATED"

    const val RESET_UPSTREAM_CONNECTIONS = "xyz.nekobyte.nekobox.RESET_UPSTREAM_CONNECTIONS"

    // The traffic totals of the group in the Long extra EXTRA_GROUP_ID were cleared. A running service keeps totals of
    // its own and stores them when it stops, so it counts that group's profiles from zero again.
    const val CLEAR_TRAFFIC = "xyz.nekobyte.nekobox.CLEAR_TRAFFIC"
    const val EXTRA_GROUP_ID = "xyz.nekobyte.nekobox.EXTRA_GROUP_ID"

    // The app's process drew the widgets again: the service posts its latest speed to them, even unchanged.
    const val WIDGET_REDRAWN = "xyz.nekobyte.nekobox.WIDGET_REDRAWN"
}
