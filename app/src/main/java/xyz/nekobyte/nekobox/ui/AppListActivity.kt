package xyz.nekobyte.nekobox.ui

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.util.SparseBooleanArray
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.annotation.UiThread
import androidx.annotation.VisibleForTesting
import androidx.core.util.set
import androidx.core.view.ViewCompat
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.fastscroll.FastScrollerBuilder
import me.zhanghai.android.fastscroll.PopupTextProvider
import xyz.nekobyte.nekobox.BuildConfig
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.databinding.LayoutAppListBinding
import xyz.nekobyte.nekobox.databinding.LayoutAppsItemBinding
import xyz.nekobyte.nekobox.ktx.crossFadeFrom
import xyz.nekobyte.nekobox.utils.PackageCache
import xyz.nekobyte.nekobox.widget.ListListener
import kotlin.coroutines.coroutineContext

class AppListActivity : ThemedActivity() {
    companion object {
        private const val SWITCH = "switch"

        /**
         * The packages to start from, one a line. A caller that passes it gets the picked list back in the result under
         * the same key, and the editors' draft (DataStore.routePackages) is left alone.
         */
        const val EXTRA_PACKAGES = "xyz.nekobyte.nekobox.AppListActivity.PACKAGES"

        /**
         * Leave out the system package android, which PackageCache lists but a Tailcat profile cannot be given (its apps
         * are package names with a dot). The route picker offers it.
         */
        const val EXTRA_APPS_ONLY = "xyz.nekobyte.nekobox.AppListActivity.APPS_ONLY"

        private const val SYSTEM_PACKAGE = "android"

        /** Runs on the loader's thread before the installed apps are read; tests hold the load there. */
        @VisibleForTesting
        internal var beforeLoad: suspend () -> Unit = {}

        private val cachedApps
            get() = PackageCache.installedPackages.toMutableMap().apply {
                remove(BuildConfig.APPLICATION_ID)
            }
    }

    private class ProxiedApp(
        private val pm: PackageManager,
        private val appInfo: ApplicationInfo,
        override val packageName: String,
    ) : AppFilterEntry {
        override val name: CharSequence = appInfo.loadLabel(pm) // cached for sorting
        val icon: Drawable get() = appInfo.loadIcon(pm)
        override val uid get() = appInfo.uid
        override val sys get() = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
    }

    private inner class AppViewHolder(val binding: LayoutAppsItemBinding) :
        RecyclerView.ViewHolder(
            binding.root,
        ),
        View.OnClickListener {
        private lateinit var item: ProxiedApp

        init {
            binding.root.setOnClickListener(this)
        }

        fun bind(app: ProxiedApp) {
            item = app
            binding.itemicon.setImageDrawable(app.icon)
            binding.title.text = app.name
            binding.desc.text = "${app.packageName} (${app.uid})"
            handlePayload(listOf(SWITCH))
        }

        fun handlePayload(payloads: List<String>) {
            if (payloads.contains(SWITCH)) {
                val selected = isProxiedApp(item)
                binding.itemcheck.isChecked = selected
            }
        }

        override fun onClick(v: View?) {
            // Apps of one UID go in or out together; every other listed name stays, also one without a row here, such as a
            // pasted package that is not installed.
            val uidPackages = apps.filter { it.uid == item.uid }.map { it.packageName }
            val others = selection.lineSequence().filter { it.isNotEmpty() && it !in uidPackages }.toList()
            selection = (if (isProxiedApp(item)) others else others + uidPackages).joinToString("\n")
            showSelection()
        }
    }

    private inner class AppsAdapter :
        RecyclerView.Adapter<AppViewHolder>(),
        PopupTextProvider {
        var filteredApps = apps

        // The installed apps' rows only: which are checked is the main thread's, from the selection as it is then. A
        // screen restored in a new process starts before the app's own package list is, so this reads it.
        suspend fun load(): List<ProxiedApp> {
            beforeLoad()
            PackageCache.reload()
            return cachedApps.mapNotNull { (packageName, packageInfo) ->
                coroutineContext[Job]!!.ensureActive()
                if (appsOnly && packageName == SYSTEM_PACKAGE) return@mapNotNull null
                packageInfo.applicationInfo?.let { ProxiedApp(packageManager, it, packageName) }
            }
        }

        override fun onBindViewHolder(holder: AppViewHolder, position: Int) = holder.bind(filteredApps[position])

        override fun onBindViewHolder(holder: AppViewHolder, position: Int, payloads: List<Any>) {
            if (payloads.isNotEmpty()) {
                @Suppress("UNCHECKED_CAST")
                holder.handlePayload(payloads as List<String>)
                return
            }

            onBindViewHolder(holder, position)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder = AppViewHolder(LayoutAppsItemBinding.inflate(layoutInflater, parent, false))

        override fun getItemCount(): Int = filteredApps.size

        fun computeFiltered(constraint: CharSequence) = filterApps(
            apps = apps,
            query = constraint,
            includeSystem = sysApps,
        )

        fun publishFiltered(result: List<ProxiedApp>) {
            filteredApps = result
            @Suppress("NotifyDataSetChanged")
            notifyDataSetChanged()
            if (apps.isNotEmpty() && result.isEmpty()) {
                val query = binding.search.text ?: ""
                // The hint helps only when showing system apps would bring one up.
                val systemWouldMatch = !sysApps && filterApps(apps, query, includeSystem = true).any { it.sys }
                binding.appPlaceholder.showNoMatch(true, query, systemWouldMatch)
            } else if (apps.isNotEmpty()) {
                binding.appPlaceholder.showNoMatch(false, "", false)
            }
        }

        override fun getPopupText(view: View, position: Int): CharSequence = filteredApps[position].name.firstOrNull()?.toString() ?: ""
    }

    private val loading by lazy { binding.loading }

    private lateinit var binding: LayoutAppListBinding
    private val proxiedUids = SparseBooleanArray()
    private var loader: Job? = null
    private var filterJob: Job? = null

    @Volatile
    private var apps = emptyList<ProxiedApp>()
    private val appsAdapter = AppsAdapter()

    @UiThread
    private fun applyFilter(constraint: String = binding.search.text?.toString() ?: "", debounceMs: Long = 0) {
        filterJob?.cancel()
        filterJob = lifecycleScope.launch {
            if (debounceMs > 0) delay(debounceMs)
            val result = withContext(Dispatchers.Default) { appsAdapter.computeFiltered(constraint) }
            if (isActive) appsAdapter.publishFiltered(result)
        }
    }

    private val appsOnly by lazy { intent.getBooleanExtra(EXTRA_APPS_ONLY, false) }

    // The list of a caller that passed EXTRA_PACKAGES, kept with this screen's state; null: the editors' draft.
    @Volatile
    private var ownSelection: String? = null

    private var selection: String
        get() = ownSelection ?: DataStore.routePackages
        set(value) {
            if (ownSelection == null) {
                DataStore.routePackages = value
            } else {
                ownSelection = value
                setResult(RESULT_OK, Intent().putExtra(EXTRA_PACKAGES, value))
            }
        }

    /**
     * Checks the rows of the apps in the selection, on the main thread only: as the rows arrive and after each change of
     * the selection, so a change made while the apps load is what they show once loaded.
     */
    @UiThread
    private fun showSelection() {
        proxiedUids.clear()
        val byName = apps.associateBy { it.packageName }
        for (line in selection.lineSequence()) byName[line]?.let { proxiedUids[it.uid] = true }
        appsAdapter.notifyItemRangeChanged(0, appsAdapter.itemCount, SWITCH)
    }

    private fun isProxiedApp(app: ProxiedApp) = proxiedUids[app.uid]

    @UiThread
    private fun loadApps() {
        loader?.cancel()
        loader = lifecycleScope.launch {
            loading.crossFadeFrom(binding.list)
            val adapter = binding.list.adapter as AppsAdapter
            apps = withContext(Dispatchers.IO) { adapter.load() }
            showSelection()
            resort()
            if (apps.isEmpty()) {
                binding.list.visibility = View.GONE
                binding.appPlaceholder.showUnreadable()
                binding.appPlaceholder.root.crossFadeFrom(loading)
            } else {
                binding.list.crossFadeFrom(loading)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = LayoutAppListBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.appPlaceholder.openSettings.setOnClickListener {
            val intent =
                Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = android.net.Uri.fromParts("package", packageName, null)
                }
            startActivity(intent)
        }

        ownSelection = savedInstanceState?.getString(EXTRA_PACKAGES) ?: intent.getStringExtra(EXTRA_PACKAGES)
        // A restored screen answers with what was picked before.
        if (savedInstanceState?.containsKey(EXTRA_PACKAGES) == true) selection = ownSelection!!

        setSupportActionBar(binding.toolbar)
        supportActionBar?.apply {
            setTitle(R.string.select_apps)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.ic_close)
        }

        binding.list.layoutManager = LinearLayoutManager(this, RecyclerView.VERTICAL, false)
        binding.list.itemAnimator = DefaultItemAnimator()
        binding.list.adapter = appsAdapter
        FastScrollerBuilder(binding.list).useMd2Style().build()

        ViewCompat.setOnApplyWindowInsetsListener(binding.root, ListListener)

        binding.search.addTextChangedListener {
            applyFilter(it?.toString() ?: "", debounceMs = 250)
        }

        binding.showSystemApps.isChecked = sysApps
        binding.showSystemApps.setOnCheckedChangeListener { _, isChecked ->
            sysApps = isChecked
            applyFilter()
        }

        loadApps()
    }

    @Volatile
    private var sysApps = false

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.app_list_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_invert_selections -> {
                // Before the apps are read there is nothing to invert: the selection would come out empty.
                if (apps.isEmpty()) return true
                // The selection changes at once, so a picker closed right after returns it.
                selection = apps.filter { !isProxiedApp(it) }
                    .joinToString("\n") { it.packageName }
                showSelection()
                resort()
                return true
            }

            R.id.action_clear_selections -> {
                selection = ""
                showSelection()
                resort()
            }

            R.id.action_export_clipboard -> {
                val success = NekoBox.trySetPrimaryClip("false\n$selection")
                Snackbar.make(
                    binding.list,
                    if (success) R.string.action_export_msg else R.string.action_export_err,
                    Snackbar.LENGTH_LONG,
                ).show()
                return true
            }

            R.id.action_import_clipboard -> {
                val proxiedAppString =
                    NekoBox.clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                if (!proxiedAppString.isNullOrEmpty()) {
                    val i = proxiedAppString.indexOf('\n')
                    // One package a line, as the lists keep them: pasted text brings spaces and blank lines. A line that is
                    // no package name, such as an address from a copied profile list, refuses the whole paste before
                    // anything changes: the selection goes into the result and the saved state.
                    val lines = if (i < 0) emptyList() else proxiedAppString.substring(i + 1).lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
                    // A list this picker copies comes back, android (which has no dot) included where it is offered.
                    if (lines.all { PackageCache.isPackageName(it) || (!appsOnly && it == SYSTEM_PACKAGE) }) {
                        val apps = lines.joinToString("\n")
                        selection = apps
                        Snackbar.make(
                            binding.list,
                            R.string.action_import_msg,
                            Snackbar.LENGTH_LONG,
                        ).show()
                        showSelection()
                        return true
                    }
                }
                Snackbar.make(binding.list, R.string.action_import_err, Snackbar.LENGTH_LONG).show()
            }
        }
        return super.onOptionsItemSelected(item)
    }

    // Checked apps first, then by name; on the main thread, as the checks are.
    @UiThread
    private fun resort() {
        apps = apps.sortedWith(compareBy({ !isProxiedApp(it) }, { it.name.toString() }))
        applyFilter()
    }

    override fun onSupportNavigateUp(): Boolean {
        if (!super.onSupportNavigateUp()) finish()
        return true
    }

    override fun supportNavigateUpTo(upIntent: Intent) = super.supportNavigateUpTo(upIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))

    override fun onKeyUp(keyCode: Int, event: KeyEvent?) = if (keyCode == KeyEvent.KEYCODE_MENU) {
        if (binding.toolbar.isOverflowMenuShowing) binding.toolbar.hideOverflowMenu() else binding.toolbar.showOverflowMenu()
    } else {
        super.onKeyUp(keyCode, event)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        ownSelection?.let { outState.putString(EXTRA_PACKAGES, it) }
    }

    override fun onDestroy() {
        loader?.cancel()
        filterJob?.cancel()
        super.onDestroy()
    }
}
