package xyz.nekobyte.nekobox.ui

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import xyz.nekobyte.nekobox.R

/**
 * A screen of the main window, a key of its back stack. The drawer's destinations sit on Home; the others are pushed on
 * their [parent] (Connections and Logs on Diagnostics, Local API on Settings).
 */
sealed interface Destination : Parcelable {
    /** The destination this one is pushed on; null for Home and the drawer's. */
    val parent: Destination? get() = null

    /** The id of the view that holds this destination's fragment, the same in every activity, so a restored fragment finds it. */
    val containerId: Int

    /** This destination's screen, new. */
    fun newFragment(): ComposeToolbarFragment

    @Parcelize
    data object Home : Destination {
        override val containerId get() = R.id.destination_home
        override fun newFragment() = ConfigurationFragment()
    }

    @Parcelize
    data object Proxies : Destination {
        override val containerId get() = R.id.destination_proxies
        override fun newFragment() = ProxiesFragment()
    }

    @Parcelize
    data object Groups : Destination {
        override val containerId get() = R.id.destination_groups
        override fun newFragment() = GroupFragment()
    }

    @Parcelize
    data object Routing : Destination {
        override val containerId get() = R.id.destination_routing
        override fun newFragment() = RouteFragment()
    }

    @Parcelize
    data object Dns : Destination {
        override val containerId get() = R.id.destination_dns
        override fun newFragment() = DnsFragment()
    }

    @Parcelize
    data object Firewall : Destination {
        override val containerId get() = R.id.destination_firewall
        override fun newFragment() = FirewallFragment()
    }

    @Parcelize
    data object Tailscale : Destination {
        override val containerId get() = R.id.destination_tailscale
        override fun newFragment() = TailscaleFragment()
    }

    @Parcelize
    data object Tailcat : Destination {
        override val containerId get() = R.id.destination_tailcat
        override fun newFragment() = TailcatFragment()
    }

    @Parcelize
    data object Nebula : Destination {
        override val containerId get() = R.id.destination_nebula
        override fun newFragment() = NebulaFragment()
    }

    @Parcelize
    data object Diagnostics : Destination {
        override val containerId get() = R.id.destination_diagnostics
        override fun newFragment() = DiagnosticsFragment()
    }

    @Parcelize
    data object Connections : Destination {
        override val parent get() = Diagnostics
        override val containerId get() = R.id.destination_connections
        override fun newFragment() = ConnectionsFragment()
    }

    @Parcelize
    data object Logs : Destination {
        override val parent get() = Diagnostics
        override val containerId get() = R.id.destination_logs
        override fun newFragment() = LogcatFragment()
    }

    @Parcelize
    data object Backup : Destination {
        override val containerId get() = R.id.destination_backup
        override fun newFragment() = BackupFragment()
    }

    @Parcelize
    data object Settings : Destination {
        override val containerId get() = R.id.destination_settings
        override fun newFragment() = SettingsFragment()
    }

    @Parcelize
    data object LocalApi : Destination {
        override val parent get() = Settings
        override val containerId get() = R.id.destination_local_api
        override fun newFragment() = LocalApiFragment()
    }

    @Parcelize
    data object About : Destination {
        override val containerId get() = R.id.destination_about
        override fun newFragment() = AboutFragment()
    }
}

/** The back stack that shows [destination]: Home, then its parents, then itself. A drawer item replaces all but Home. */
fun stackOf(destination: Destination): List<Destination> = when (destination) {
    Destination.Home -> listOf(Destination.Home)
    else -> stackOf(destination.parent ?: Destination.Home) + destination
}

/** The local API's `ui.navigate` names of the main window's screens. */
val uiNavigateDestinations = mapOf(
    "profiles" to Destination.Home,
    "groups" to Destination.Groups,
    "proxies" to Destination.Proxies,
    "routes" to Destination.Routing,
    "dns" to Destination.Dns,
    "firewall" to Destination.Firewall,
    "tailscale" to Destination.Tailscale,
    "tailcat" to Destination.Tailcat,
    "nebula" to Destination.Nebula,
    "settings" to Destination.Settings,
    "diagnostics" to Destination.Diagnostics,
    // Tools became Diagnostics; the name stays for the API's callers.
    "tools" to Destination.Diagnostics,
    "connections" to Destination.Connections,
    "logs" to Destination.Logs,
    "backup" to Destination.Backup,
)
