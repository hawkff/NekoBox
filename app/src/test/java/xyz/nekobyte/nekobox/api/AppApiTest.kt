package xyz.nekobyte.nekobox.api

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import androidx.work.Configuration
import androidx.work.WorkManager
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAppTask
import xyz.nekobyte.nekobox.GroupLayout
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.database.*
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.hysteria.HysteriaBean
import xyz.nekobyte.nekobox.fmt.internal.ChainBean
import xyz.nekobyte.nekobox.fmt.socks.SOCKSBean
import xyz.nekobyte.nekobox.fmt.tailcat.FakeTailcatTools
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatTools
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ui.BackupRecovery
import xyz.nekobyte.nekobox.utils.Theme
import xyz.nekobyte.nekobox.utils.Util
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class AppApiTest {
    private lateinit var service: ApiServiceFixture
    private lateinit var runtime: ApiRuntime
    private lateinit var api: AppApi
    private val logSink = Logs.sink

    // Runs when a rule's destinations are checked, inside the command that checks them.
    private var duringRouteCheck = {}

    // Stands in for the core's matcher, which needs the native library: only an unclosed pattern is broken.
    private val core = { json: String, _: String ->
        duringRouteCheck()
        require("(?i)(\"" !in json) { "domain_regex: missing closing )" }
        false
    }

    @Before
    fun setup() {
        ConfigBuilderTestEnv.reset()
        DataStore.serviceState = BaseService.State.Stopped
        val context = RuntimeEnvironment.getApplication()
        Logs.sink = {}
        runCatching { WorkManager.getInstance(context) }.getOrElse {
            WorkManager.initialize(context, Configuration.Builder().setDefaultProcessName(context.packageName).build())
            WorkManager.getInstance(context)
        }
        service = ApiServiceFixture(context)
        runtime = ApiRuntime(service.context)
        runtime.connect()
        api = AppApi(context, runtime, core)
    }

    @After
    fun cleanup() {
        if (::runtime.isInitialized) runtime.close()
        Logs.sink = logSink
    }

    private fun response(command: String, params: JSONObject = JSONObject()) = runBlocking {
        withContext(Dispatchers.IO) { api.response(command, params.toString()) }
    }
    private fun result(command: String, params: JSONObject = JSONObject()): Any {
        val response = response(command, params)
        assertFalse("$command: $response", response.has("error"))
        return response.get("result")
    }
    private fun objectResult(command: String, params: JSONObject = JSONObject()) = result(command, params) as JSONObject
    private fun params(vararg pairs: Pair<String, Any>) = JSONObject().apply { pairs.forEach { put(it.first, it.second) } }
    private fun group() = objectResult("groups.create", params("name" to "API fixture")).getLong("id")
    private fun profile(groupId: Long) = objectResult("profiles.create", params("groupId" to groupId, "type" to 0, "configuration" to params("name" to "fixture", "serverAddress" to "192.0.2.1", "serverPort" to 1080)))
    private fun error(code: String, command: String, params: JSONObject) {
        assertEquals(command, code, response(command, params).getJSONObject("error").getString("code"))
    }

    @Test
    fun catalogRejectsUnknownAndMissingParametersForEveryCommand() {
        val catalog = objectResult("api.describe").getJSONObject("commands")
        assertTrue(catalog.length() >= 60)
        catalog.keysSet().forEach { command ->
            val definition = catalog.getJSONObject(command)
            val properties = definition.getJSONObject("parameters").getJSONObject("properties")
            val example = JSONObject()
            val required = definition.getJSONArray("required")
            for (index in 0 until required.length()) {
                val key = required.getString(index)
                example.put(
                    key,
                    when (properties.getJSONObject(key).getString("type")) {
                        "integer" -> 1
                        "boolean" -> false
                        "object" -> JSONObject()
                        "array" -> JSONArray()
                        else -> "example"
                    },
                )
            }
            properties.keysSet().forEach { key ->
                error("invalid_parameters", command, JSONObject(example.toString()).put(key, JSONObject.NULL))
            }
            error("invalid_parameters", command, params("unexpected" to true))
            if (catalog.getJSONObject(command).getJSONArray("required").length() > 0) {
                error("invalid_parameters", command, JSONObject())
            }
        }
        val openApi = objectResult("api.openapi")
        assertEquals("3.1.0", openApi.getString("openapi"))
        val paths = openApi.getJSONObject("paths")
        assertEquals(catalog.keysSet().map { "/v1/$it" }.toSet() + "/v1", paths.keysSet())
        catalog.keysSet().forEach { name ->
            val schema = paths.getJSONObject("/v1/$name").getJSONObject("post").getJSONObject("requestBody")
                .getJSONObject("content").getJSONObject("application/json").getJSONObject("schema")
            assertFalse(schema.getBoolean("additionalProperties"))
            assertEquals(catalog.getJSONObject(name).getJSONObject("parameters").toString(), schema.toString())
        }
        error("unknown_operation", "unknown.command", JSONObject())
        val malformed = runBlocking { withContext(Dispatchers.IO) { api.response("profiles.get", "{") } }
        assertEquals("invalid_parameters", malformed.getJSONObject("error").getString("code"))
    }

    @Test
    fun profileCrudPreservesCountersAndRequiresExplicitSecretExport() {
        val group = group()
        val id = profile(group).getLong("id")
        objectResult("profiles.update", params("id" to id, "configuration" to params("password" to "fictional-secret", "name" to "updated")))
        val safe = objectResult("profiles.get", params("id" to id))
        assertEquals("updated", safe.getString("name"))
        assertFalse(safe.has("configuration"))
        assertFalse(objectResult("profiles.list").toString().contains("fictional-secret"))
        val full = objectResult("profiles.get", params("id" to id, "includeSecrets" to true))
        assertEquals("fictional-secret", full.getJSONObject("configuration").getString("password"))
        error("secrets_required", "profiles.export", params("id" to id, "includeSecrets" to false))
        assertTrue(objectResult("profiles.export", params("id" to id, "includeSecrets" to true)).getString("text").isNotBlank())
        error("invalid_parameters", "profiles.update", params("id" to id, "configuration" to params("serverPort" to "1080")))
        error("invalid_parameters", "profiles.update", params("id" to id, "configuration" to params("serverPort" to 65536)))
        error("invalid_parameters", "profiles.update", params("id" to id, "configuration" to params("name" to "must-not-commit", "finalAddress" to "198.51.100.1")))
        assertEquals("updated", objectResult("profiles.get", params("id" to id)).getString("name"))
        objectResult("profiles.select", params("id" to id))
        assertEquals(id, DataStore.selectedProxy)
        error("confirmation_required", "profiles.delete", params("id" to id, "confirm" to false))
        objectResult("profiles.delete", params("id" to id, "confirm" to true))
        error("not_found", "profiles.get", params("id" to id))
        assertEquals(0L, DataStore.selectedProxy)
    }

    @Test
    fun retiredHysteriaProfilesRemainReadableButCannotBeCreatedChangedOrRun() {
        val group = group()
        val legacy = ProxyEntity(groupId = group).putBean(
            HysteriaBean().apply {
                protocolVersion = 1
                name = "legacy"
                authPayload = "fictional-legacy-secret"
                initializeDefaultValues()
            },
        ).also { it.id = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.addProxy(it) } }
        val id = legacy.id
        val safe = objectResult("profiles.get", params("id" to id))
        assertFalse(safe.getBoolean("canBuild"))
        assertFalse(safe.has("configuration"))
        val full = objectResult("profiles.get", params("id" to id, "includeSecrets" to true)).getJSONObject("configuration")
        assertEquals(1, full.getInt("protocolVersion"))
        assertEquals("fictional-legacy-secret", full.getString("authPayload"))
        assertTrue(objectResult("profiles.export", params("id" to id, "includeSecrets" to true)).getString("text").startsWith("hysteria://"))
        error("invalid_parameters", "profiles.create", params("groupId" to group, "type" to ProxyEntity.TYPE_HYSTERIA, "configuration" to full))
        error("invalid_parameters", "profiles.create", params("groupId" to group, "type" to ProxyEntity.TYPE_CONFIG, "configuration" to params("type" to 1, "config" to """{"type":"hysteria","server":"192.0.2.1","server_port":443}""")))
        error("invalid_parameters", "profiles.update", params("id" to id, "configuration" to params("name" to "changed")))
        error("invalid_parameters", "profiles.clone", params("id" to id, "groupId" to group))
        error("invalid_parameters", "profiles.select", params("id" to id))
        error("invalid_parameters", "plugins.inspect", params("name" to "hysteria-plugin"))
        error("invalid_parameters", "profiles.test", params("id" to id))
        error("invalid_parameters", "service.start", params("id" to id))
        DataStore.serviceState = BaseService.State.Connected
        error("invalid_parameters", "service.reload", params("id" to id))
        DataStore.serviceState = BaseService.State.Stopped
        val current = objectResult("profiles.create", params("groupId" to group, "type" to ProxyEntity.TYPE_HYSTERIA, "configuration" to params("protocolVersion" to 2))).getLong("id")
        error("invalid_parameters", "profiles.update", params("id" to current, "configuration" to params("protocolVersion" to 1)))
        assertEquals(2, objectResult("profiles.get", params("id" to current, "includeSecrets" to true)).getJSONObject("configuration").getInt("protocolVersion"))
        assertEquals("legacy", objectResult("profiles.get", params("id" to id)).getString("name"))
        assertEquals(2, objectResult("profiles.list").getInt("total"))
    }

    @Test
    fun allRegisteredProtocolsHaveTypedConfigurationAndRoundTripDefaults() {
        val types = result("profiles.types") as JSONArray
        assertEquals(ProtocolRegistry.all.size, types.length())
        ProtocolRegistry.all.forEach { descriptor ->
            val bean = descriptor.beanClass.getDeclaredConstructor().newInstance().apply { initializeDefaultValues() }
            val json = ApiBean.encode(bean)
            val copy = descriptor.beanClass.getDeclaredConstructor().newInstance().apply { initializeDefaultValues() }
            try {
                ApiBean.patch(copy, json)
            } catch (failure: Exception) {
                throw AssertionError(descriptor.beanClass.simpleName, failure)
            }
            assertEquals(descriptor.beanClass.simpleName, json.toString(), ApiBean.encode(copy).toString())
            assertEquals(json.keysSet(), ApiBean.describe(bean).keysSet())
            assertFalse(json.has("finalAddress"))
            assertFalse(json.has("finalPort"))
        }
    }

    @Test
    fun cloningImportAndReorderDoNotOverwriteOriginalProfiles() {
        val group = group()
        val first = profile(group).getLong("id")
        val second = objectResult("profiles.clone", params("id" to first, "groupId" to group, "name" to "copy")).getLong("id")
        assertNotEquals(first, second)
        objectResult("profiles.reorder", params("groupId" to group, "ids" to JSONArray(listOf(second, first))))
        assertEquals(second, objectResult("profiles.list", params("groupId" to group)).getJSONArray("items").getJSONObject(0).getLong("id"))
        error("invalid_parameters", "profiles.reorder", params("groupId" to group, "ids" to JSONArray(listOf(first, first))))
        error("invalid_parameters", "profiles.list", params("offset" to -1))
        error("invalid_parameters", "profiles.list", params("limit" to 1001))
        objectResult("profiles.import", params("groupId" to group, "text" to "socks5://192.0.2.2:1080#Imported"))
        assertEquals(3, objectResult("profiles.list", params("groupId" to group)).getInt("total"))
    }

    @Test
    fun profileImportsExplainRefusedMasksWithoutEchoingTheLink() {
        val target = group()
        val mask = java.net.URLEncoder.encode("""{"tcp":[{"type":"fragment","settings":{"script":"private-value"}}]}""", "UTF-8")
        val link = "trojan://private-value@192.0.2.1:443?security=tls&fm=$mask"
        val expected = RuntimeEnvironment.getApplication().getString(R.string.xray_mask_unsafe)
        val failed = response("profiles.import", params("groupId" to target, "text" to link)).getJSONObject("error")
        assertEquals("invalid_parameters", failed.getString("code"))
        assertEquals(expected, failed.getString("message"))
        val partial = objectResult("profiles.import", params("groupId" to target, "text" to "$link\nsocks5://192.0.2.2:1080"))
        assertEquals(1, partial.getInt("created"))
        assertEquals(expected, partial.getJSONArray("reasons").getString(0))
    }

    @Test
    fun tailcatProfilesAreCheckedClonedWithoutGrantsAndNeverSelected() {
        val tools = FakeTailcatTools()
        val original = TailcatTools.runner
        TailcatTools.runner = tools
        try {
            val group = group()
            val address = "tcEXAMPLEonlyNOTaREALaddress" + "Fictional0123456789_-".repeat(3)
            val key = "privkey:" + "0123456789abcdef".repeat(4)
            fun configuration(vararg extra: Pair<String, Any>) = params(
                "address" to address,
                "clientPrivateKey" to key,
                "clientPublicKey" to "nodekey:" + "f".repeat(64),
                "apps" to JSONArray(listOf("com.termux")),
                *extra,
            )
            fun secrets(id: Long) = objectResult("profiles.get", params("id" to id, "includeSecrets" to true)).getJSONObject("configuration")
            val id = objectResult("profiles.create", params("groupId" to group, "type" to ProxyEntity.TYPE_TAILCAT, "configuration" to configuration())).getLong("id")
            assertEquals("nodekey:" + "0123456789abcdef".repeat(4).reversed(), secrets(id).getString("clientPublicKey"))
            val listed = objectResult("profiles.list").toString()
            assertFalse(listed.contains(address) || listed.contains(key))

            error("invalid_parameters", "profiles.create", params("groupId" to group, "type" to ProxyEntity.TYPE_TAILCAT, "configuration" to configuration("address" to "tc")))
            error("invalid_parameters", "profiles.update", params("id" to id, "configuration" to params("exitDns" to "dns.google")))
            tools.parseCode = "legacy"
            val legacy = response("profiles.create", params("groupId" to group, "type" to ProxyEntity.TYPE_TAILCAT, "configuration" to configuration())).getJSONObject("error")
            assertEquals("invalid_parameters", legacy.getString("code"))
            assertFalse(legacy.getString("message").contains(address))
            tools.parseCode = null

            val clone = objectResult("profiles.clone", params("id" to id, "groupId" to group)).getLong("id")
            assertEquals("", secrets(clone).getString("clientPrivateKey"))
            assertEquals("", secrets(clone).getString("clientPublicKey"))
            assertEquals(0, secrets(clone).getJSONArray("apps").length())
            assertEquals(address, secrets(clone).getString("address"))
            assertEquals(key, secrets(id).getString("clientPrivateKey"))

            // An imported link never brings a key or apps, even one made to carry them.
            val full = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id)!!.tailcatBean!! }
            val crafted = "sn://tailcat?" + Util.b64EncodeUrlSafe(Util.zlibCompress(KryoConverters.serialize(full), 9))
            objectResult("profiles.import", params("groupId" to group, "text" to crafted))
            val imported = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getByGroup(group).last().tailcatBean!! }
            assertFalse(imported.hasGrants())
            assertEquals(address, imported.address)
            assertEquals(address, objectResult("profiles.export", params("id" to id, "includeSecrets" to true)).getString("text"))
            val config = response("profiles.export", params("id" to id, "includeSecrets" to true, "format" to "config")).getJSONObject("error")
            assertEquals("invalid_parameters", config.getString("code"))
            assertEquals(RuntimeEnvironment.getApplication().getString(xyz.nekobyte.nekobox.R.string.tailcat_export_refused), config.getString("message"))

            error("invalid_parameters", "profiles.create", params("groupId" to group, "type" to ProxyEntity.TYPE_CHAIN, "configuration" to params("proxies" to JSONArray(listOf(id)))))
            error("invalid_parameters", "profiles.select", params("id" to id))
            error("invalid_parameters", "automation.set", params("rules" to JSONArray().put(params("kind" to "WIFI", "action" to "CONNECT", "profileId" to id))))
            // An archive under Tailcat's type id counts as selectable, and still cannot run.
            val archive = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.addProxy(ProxyEntity(groupId = group).putBean(xyz.nekobyte.nekobox.fmt.ArchivedBean(ProxyEntity.TYPE_TAILCAT, byteArrayOf(1, 2, 3)))) }
            error("invalid_parameters", "automation.set", params("rules" to JSONArray().put(params("kind" to "WIFI", "action" to "CONNECT", "profileId" to archive))))
            error("invalid_parameters", "service.start", params("id" to id))
            DataStore.serviceState = BaseService.State.Connected
            error("invalid_parameters", "service.reload", params("id" to id))
            DataStore.serviceState = BaseService.State.Stopped
            assertNotEquals(id, DataStore.selectedProxy)
        } finally {
            TailcatTools.runner = original
        }
    }

    @Test
    fun aTailcatUpdateNeverUndoesAnAppRemovedMeanwhile() {
        val original = TailcatTools.runner
        val tools = FakeTailcatTools()
        // Runs while the update checks the patched copy, after it was read.
        var meanwhile = {}
        TailcatTools.runner = TailcatTools.Runner { command, input ->
            if (command == "parse") meanwhile()
            tools.run(command, input)
        }
        try {
            val configuration = params(
                "name" to "Mac",
                "address" to "tcEXAMPLEonlyNOTaREALaddress" + "Fictional0123456789_-".repeat(3),
                "apps" to JSONArray(listOf("com.termux", "dev.example.herdr")),
            )
            val id = objectResult("profiles.create", params("groupId" to group(), "type" to ProxyEntity.TYPE_TAILCAT, "configuration" to configuration)).getLong("id")
            fun stored() = ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id)!!.tailcatBean!! }

            objectResult("profiles.update", params("id" to id, "configuration" to params("name" to "Laptop")))
            assertEquals("Laptop", stored().name)
            assertEquals(listOf("com.termux", "dev.example.herdr"), stored().apps)

            meanwhile = {
                meanwhile = {}
                // An editor's save that removes an app, on the update's own thread.
                ProfileDatabase.proxyDao.updateBean(id, ProfileDatabase.proxyDao.getById(id)!!.tailcatBean!!.apply { apps = mutableListOf("com.termux") })
            }
            error("conflict", "profiles.update", params("id" to id, "configuration" to params("name" to "Desk")))
            assertEquals("Laptop", stored().name)
            assertEquals(listOf("com.termux"), stored().apps)
        } finally {
            TailcatTools.runner = original
        }
    }

    // A running VPN drops an app removed through the API (ProfileManager.revokingTailcatChanges); other updates say nothing.
    @Test
    fun removingATailcatAppWhileConnectedTellsTheService() {
        val original = TailcatTools.runner
        TailcatTools.runner = FakeTailcatTools()
        fun told() = shadowOf(RuntimeEnvironment.getApplication()).broadcastIntents.count { it.action == xyz.nekobyte.nekobox.Action.TAILCAT_CHANGED }
        try {
            val group = group()
            val configuration = params(
                "name" to "Mac",
                "address" to "tcEXAMPLEonlyNOTaREALaddress" + "Fictional0123456789_-".repeat(3),
                "apps" to JSONArray(listOf("com.termux", "dev.example.herdr")),
            )
            val id = objectResult("profiles.create", params("groupId" to group, "type" to ProxyEntity.TYPE_TAILCAT, "configuration" to configuration)).getLong("id")
            val socks = profile(group).getLong("id")
            DataStore.serviceState = BaseService.State.Connected
            objectResult("profiles.update", params("id" to id, "configuration" to params("apps" to JSONArray(listOf("com.termux")))))
            assertEquals(listOf("com.termux"), ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.getById(id)!!.tailcatBean!! }.apps)
            assertEquals(1, told())
            objectResult("profiles.update", params("id" to socks, "configuration" to params("name" to "renamed")))
            assertEquals(1, told())
        } finally {
            DataStore.serviceState = BaseService.State.Stopped
            TailcatTools.runner = original
        }
    }

    @Test
    fun enabledRulesTheCoreWouldRefuseAreRefused() {
        for (values in listOf(
            params("port" to "http"),
            params("sourcePort" to "2000:1000"),
            params("ruleset" to "https://example.org/list.srs"),
            params("ip" to "geoip:nowhere"),
            params("domains" to "regexp:("),
        )) {
            error("invalid_parameters", "rules.create", params("values" to values))
        }
        // Off, a rule is stored as given; turning it on checks it, and a fixed one turns on.
        val off = objectResult("rules.create", params("values" to params("port" to "http", "enabled" to false))).getLong("id")
        error("invalid_parameters", "rules.update", params("id" to off, "values" to params("enabled" to true)))
        objectResult("rules.update", params("id" to off, "values" to params("port" to "80", "enabled" to true)))
        objectResult("rules.delete", params("id" to off, "confirm" to true))
    }

    // A restore that removes what a command is about to write: the command never reports a write that is not there.
    @Test
    fun aRuleOrGroupARestoreRemovesIsNeverReportedAsWritten() {
        // Another thread deletes the rule while the update checks its patch: it waits for the update to commit.
        val rule = objectResult("rules.create", params("values" to params("domains" to "full:example.invalid"))).getLong("id")
        var restore: Thread? = null
        var waited = false
        duringRouteCheck = {
            duringRouteCheck = {}
            restore = thread { ProfileDatabase.rulesDao.deleteById(rule) }.also { it.join(500) }
            waited = restore!!.isAlive
        }
        assertEquals("edited", objectResult("rules.update", params("id" to rule, "values" to params("name" to "edited"))).getString("name"))
        assertTrue(waited)
        restore!!.join(10_000)
        assertNull(ConfigBuilderTestEnv.io { ProfileDatabase.rulesDao.getById(rule) })

        // The group is deleted, or given another type, while the import checks its Tailcat node, after the group was read.
        val original = TailcatTools.runner
        val tools = FakeTailcatTools()
        var meanwhile = {}
        TailcatTools.runner = TailcatTools.Runner { command, input ->
            if (command == "parse") meanwhile().also { meanwhile = {} }
            tools.run(command, input)
        }
        try {
            val node = TailcatBean().apply {
                initializeDefaultValues()
                address = "tcEXAMPLEonlyNOTaREALaddress" + "Fictional0123456789_-".repeat(3)
            }
            val link = "sn://tailcat?" + Util.b64EncodeUrlSafe(Util.zlibCompress(KryoConverters.serialize(node), 9))
            val deleted = group()
            meanwhile = { ProfileDatabase.groupDao.deleteById(deleted) }
            error("not_found", "profiles.import", params("groupId" to deleted, "text" to link))
            assertEquals(0L, ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.countByGroup(deleted) })

            for (type in listOf(GroupType.SUBSCRIPTION, GroupType.PROXIES)) {
                val replaced = group()
                val subscription = SubscriptionBean().apply { initializeDefaultValues() }
                meanwhile = { ProfileDatabase.groupDao.updateGroup(ProfileDatabase.groupDao.getById(replaced)!!.copy(type = type, subscription = subscription)) }
                error("conflict", "profiles.import", params("groupId" to replaced, "text" to link))
                assertEquals(0L, ConfigBuilderTestEnv.io { ProfileDatabase.proxyDao.countByGroup(replaced) })
            }
        } finally {
            TailcatTools.runner = original
        }
    }

    @Test
    fun rulesProtectReferencedProfilesAndValidatePatches() {
        val group = group()
        val profile = profile(group).getLong("id")
        val rule = objectResult("rules.create", params("values" to params("domains" to "full:example.invalid", "outbound" to profile))).getLong("id")
        error("referenced", "profiles.delete", params("id" to profile, "confirm" to true))
        error("referenced", "groups.delete", params("id" to group, "confirm" to true))
        error("invalid_parameters", "rules.update", params("id" to rule, "values" to params("enabled" to "false")))
        objectResult("rules.update", params("id" to rule, "values" to params("enabled" to false, "packages" to JSONArray(listOf("org.example.client")))))
        val rules = result("rules.list") as JSONArray
        assertFalse(rules.getJSONObject(0).getBoolean("enabled"))
        objectResult("rules.reorder", params("ids" to JSONArray(listOf(rule))))
        objectResult("rules.delete", params("id" to rule, "confirm" to true))
        objectResult("groups.delete", params("id" to group, "confirm" to true))
        assertEquals(0, objectResult("profiles.list").getInt("total"))
    }

    @Test
    fun groupSchemasAndUpdatesKeepSubscriptionsPrivate() {
        val basic = group()
        val subscription = objectResult("groups.create", params("name" to "subscription", "subscription" to params("link" to "https://example.invalid/subscription/fictional-token")))
        val id = subscription.getLong("id")
        assertFalse(subscription.has("subscription"))
        assertFalse((result("groups.list") as JSONArray).toString().contains("fictional-token"))
        objectResult("groups.update", params("id" to id, "values" to params("subscription" to params("sendDeviceId" to false, "outputFormat" to 3))))
        val full = objectResult("groups.get", params("id" to id, "includeSecrets" to true)).getJSONObject("subscription")
        assertEquals(3, full.getInt("outputFormat"))
        assertFalse(full.getBoolean("sendDeviceId"))
        error("invalid_parameters", "groups.update", params("id" to id, "values" to params("subscription" to params("offeredLink" to "https://example.invalid/other"))))
        error("invalid_parameters", "groups.update", params("id" to id, "values" to params("order" to 3)))
        objectResult("groups.reorder", params("ids" to JSONArray(listOf(id, basic))))
        assertEquals(id, (result("groups.list") as JSONArray).getJSONObject(0).getLong("id"))
        assertTrue(objectResult("subscriptions.describe").has("outputFormat"))
    }

    @Test
    fun settingsValidateWholePatchBeforeWritingAndProtectInternalKeys() {
        val before = objectResult("settings.get").getString(Key.MIXED_PORT)
        error("invalid_parameters", "settings.set", params("values" to params(Key.MIXED_PORT to "2088", Key.SERVICE_MODE to "invalid")))
        assertEquals(before, objectResult("settings.get").getString(Key.MIXED_PORT))
        error("invalid_parameters", "settings.set", params("values" to params(Key.PLUGIN_SIGNER_APPROVALS to JSONArray())))
        error("invalid_parameters", "settings.set", params("values" to params(Key.MIXED_PORT to "65536")))
        error("invalid_parameters", "settings.set", params("values" to params(Key.LOG_LEVEL to 2)))
        // Theme ids run up to the newest theme, AMOLED.
        error("invalid_parameters", "settings.set", params("values" to params(Key.APP_THEME to Theme.LAST + 1)))
        assertTrue(objectResult("settings.set", params("values" to params(Key.APP_THEME to Theme.AMOLED))).getBoolean("restartRequired"))
        assertEquals(Theme.AMOLED, DataStore.appTheme)
        // A retired id is taken and stored as the theme it applies.
        objectResult("settings.set", params("values" to params(Key.APP_THEME to Theme.RETIRED_ACCENTS.first)))
        assertEquals(Theme.DYNAMIC, objectResult("settings.get").getInt(Key.APP_THEME))
        assertEquals(Theme.DYNAMIC, DataStore.configurationStore.getInt(Key.APP_THEME))
        objectResult("settings.set", params("values" to params(Key.APP_THEME to Theme.RETIRED_DRACULA)))
        assertEquals(Theme.DRACULA_M3, objectResult("settings.get").getInt(Key.APP_THEME))
        // A stored id is read as the theme it applies: retired, unset (the default) or outside Int's range.
        for ((stored, theme) in listOf(1L to Theme.DYNAMIC, 23L to Theme.DRACULA_M3, (1L shl 32) + Theme.NORD to Theme.DARK_HIGH_CONTRAST)) {
            DataStore.configurationStore.putLong(Key.APP_THEME, stored)
            assertEquals("stored $stored", theme, objectResult("settings.get").getInt(Key.APP_THEME))
        }
        DataStore.configurationStore.remove(Key.APP_THEME)
        assertEquals(Theme.DARK_HIGH_CONTRAST, objectResult("settings.get").getInt(Key.APP_THEME))
        assertTrue(objectResult("settings.set", params("values" to params(Key.MATERIAL_YOU to true))).getBoolean("restartRequired"))
        // The glass style takes only what its pickers offer.
        error("invalid_parameters", "settings.set", params("values" to params(Key.GLASS_OPACITY to "33")))
        error("invalid_parameters", "settings.set", params("values" to params(Key.GLASS_OPACITY to "025")))
        error("invalid_parameters", "settings.set", params("values" to params(Key.GLASS_BLUR to 12)))
        assertTrue(objectResult("settings.set", params("values" to params(Key.GLASS_OPACITY to "75", Key.GLASS_BLUR to "0"))).getBoolean("restartRequired"))
        assertEquals("75", DataStore.glassOpacity)
        assertEquals("0", DataStore.glassBlur)
        error("confirmation_required", "settings.set", params("values" to params(Key.ALLOW_ACCESS to true)))
        error("confirmation_required", "settings.set", params("values" to params(Key.TRUST_USER_CERTIFICATES to true)))
        assertTrue(objectResult("settings.set", params("values" to params(Key.TRUST_USER_CERTIFICATES to false))).getBoolean("restartRequired"))
        val customConfig = """{"certificate":{"store":"none"}}"""
        error("confirmation_required", "settings.set", params("values" to params(Key.GLOBAL_CUSTOM_CONFIG to customConfig)))
        objectResult("settings.set", params("values" to params(Key.GLOBAL_CUSTOM_CONFIG to customConfig), "confirm" to true))
        assertEquals(customConfig, DataStore.globalCustomConfig)
        objectResult("settings.set", params("values" to params(Key.GLOBAL_CUSTOM_CONFIG to "")))
        objectResult("settings.set", params("values" to params(Key.MIXED_PORT to "2088", Key.BYPASS_MODE to false)))
        assertEquals("2088", objectResult("settings.get").getString(Key.MIXED_PORT))
        assertFalse(DataStore.bypass)
        objectResult("settings.set", params("values" to params("webdavPassword" to "fictional-password")))
        assertTrue(objectResult("settings.get").isNull("webdavPassword"))
        assertEquals("fictional-password", objectResult("settings.get", params("includeSecrets" to true)).getString("webdavPassword"))
        // The tabs' layout from the API leaves Favorites, while it holds a favorite, as the menu does; the pin of a deleted
        // profile shows nothing to keep.
        DataStore.groupLayoutMode = GroupLayout.TWO_COLUMNS
        DataStore.updateFavoriteProfiles { it + 999_999L }
        objectResult("settings.set", params("values" to params(Key.GROUP_LAYOUT_MODE to GroupLayout.CARDS.toString())))
        assertEquals(GroupLayout.CARDS, DataStore.favoritesLayoutMode)
        DataStore.updateFavoriteProfiles { it + profile(group()).getLong("id") }
        objectResult("settings.set", params("values" to params(Key.GROUP_LAYOUT_MODE to GroupLayout.COMPACT.toString())))
        assertEquals(GroupLayout.COMPACT, DataStore.groupLayoutMode)
        assertEquals(GroupLayout.CARDS, DataStore.favoritesLayoutMode)
    }

    @Test
    fun splitTunnelingStaysABooleanSetting() {
        // Its row is a two-target switch; the API keeps describing and taking it as a boolean.
        val setting = objectResult("settings.describe").getJSONObject(Key.PROXY_APPS)
        assertEquals("boolean", setting.getString("type"))
        assertFalse(setting.getBoolean("default"))
        objectResult("settings.set", params("values" to params(Key.PROXY_APPS to true)))
        assertTrue(DataStore.proxyApps)
        assertTrue(objectResult("settings.get").getBoolean(Key.PROXY_APPS))
        objectResult("settings.set", params("values" to params(Key.PROXY_APPS to false)))
        assertFalse(DataStore.proxyApps)
        error("invalid_parameters", "settings.set", params("values" to params(Key.PROXY_APPS to "true")))
    }

    @Test
    fun reportingConsentRemainsTypedAndPersistsAcrossApiHandlers() {
        val setting = objectResult("settings.describe").getJSONObject(Key.HELP_TO_IMPROVE)
        assertEquals("boolean", setting.getString("type"))
        // Reporting stays off until the user answers.
        assertFalse(setting.getBoolean("default"))
        assertFalse(objectResult("settings.get").getBoolean(Key.HELP_TO_IMPROVE))
        assertFalse(DataStore.helpToImproveAnswered)

        DataStore.serviceState = BaseService.State.Connected
        objectResult("settings.set", params("values" to params(Key.HELP_TO_IMPROVE to true)))
        assertTrue(DataStore.helpToImprove)
        assertTrue(DataStore.helpToImproveAnswered)
        error("invalid_parameters", "settings.set", params("values" to params(Key.HELP_TO_IMPROVE to "false")))
        api = AppApi(RuntimeEnvironment.getApplication(), runtime, core)
        assertTrue(objectResult("settings.get").getBoolean(Key.HELP_TO_IMPROVE))
        assertEquals(BaseService.State.Connected, DataStore.serviceState)
    }

    @Test
    fun routingProfilesCanBeSavedExportedImportedAndDeleted() {
        objectResult("rules.create", params("values" to params("name" to "rule", "domains" to "full:example.invalid")))
        val first = objectResult("routing.save", params("name" to "first")).getLong("id")
        val exported = objectResult("routing.export", params("id" to first))
        error("confirmation_required", "routing.import", params("text" to exported.getString("link")))
        val imported = objectResult("routing.import", params("text" to exported.getString("link"), "confirm" to true))
        assertEquals(first, imported.getLong("id"))
        val second = objectResult("routing.save", params("name" to "second")).getLong("id")
        objectResult("routing.select", params("id" to first))
        objectResult("routing.rename", params("id" to first, "name" to "renamed"))
        assertEquals(first, objectResult("routing.list").getLong("activeId"))
        objectResult("routing.delete", params("id" to second, "confirm" to true))
        assertEquals(1, objectResult("routing.list").getJSONArray("items").length())
    }

    @Test
    fun malformedAutomationCannotReplaceSavedRules() {
        val id = profile(group()).getLong("id")
        val rule = params("kind" to "WIFI", "action" to "CONNECT", "profileId" to id)
        objectResult("automation.set", params("rules" to JSONArray().put(rule)))
        error("invalid_parameters", "automation.set", params("rules" to JSONArray().put(rule).put(rule)))
        assertEquals(1, objectResult("automation.get").getJSONArray("rules").length())
        error("referenced", "profiles.delete", params("id" to id, "confirm" to true))
    }

    @Test
    fun serviceAndTailscaleRequestsRejectUnavailableStateWithoutSideEffects() {
        val id = profile(group()).getLong("id")
        error("service_stopped", "service.reload", JSONObject())
        runtime.onServiceDisconnected()
        error("service_unavailable", "service.connections", JSONObject())
        error("not_found", "tailscale.status", params("sessionId" to 1))
        error("not_found", "tailscale.result", params("requestId" to 1))
        error("invalid_parameters", "tailscale.ping", params("sessionId" to 1, "peerId" to "peer", "timeoutMs" to 0))
        error("confirmation_required", "tailscale.exit", params("sessionId" to 1, "peerId" to "peer", "expectedSavedSelection" to "", "confirm" to false))
        error("not_found", "jobs.get", params("id" to "missing"))
        runtime.onServiceConnected(service.api)
        DataStore.serviceState = BaseService.State.Connected
        error("service_running", "profiles.delete", params("id" to id, "confirm" to true))
        error("service_running", "service.start", params("id" to id))
        assertEquals(id, objectResult("profiles.get", params("id" to id)).getLong("id"))
    }

    @Test
    fun backupExportAndInspectionRequireAnExplicitSecretRead() {
        profile(group())
        error("secrets_required", "backup.export", params("includeSecrets" to false))
        val content = objectResult("backup.export", params("includeSecrets" to true))
        assertFalse(content.toString().contains("local-api"))
        val inspect = objectResult("backup.inspect", params("content" to content))
        assertEquals(1, inspect.getInt("profiles"))
        assertEquals(1, inspect.getInt("groups"))
        error("confirmation_required", "backup.restore", params("content" to content, "profiles" to true, "rules" to false, "settings" to false, "confirm" to false))
        error("invalid_parameters", "backup.restore", params("content" to params("version" to 2), "profiles" to true, "rules" to false, "settings" to false, "confirm" to true))
        // Reject other versions, including a non-integer that truncates to 2.
        for (version in listOf<Any>(4294967298L, 1, 4, 7, 2.5, "2")) {
            val unreadable = JSONObject(content.toString()).put("version", version)
            error("invalid_parameters", "backup.inspect", params("content" to unreadable))
            error("invalid_parameters", "backup.restore", params("content" to unreadable, "profiles" to true, "rules" to false, "settings" to false, "confirm" to true))
        }
        for (version in listOf(3, 5, 6)) {
            assertEquals(1, objectResult("backup.inspect", params("content" to JSONObject(content.toString()).put("version", version))).getInt("profiles"))
        }
        assertEquals(1, objectResult("profiles.list").getInt("total"))
    }

    @Test
    fun unknownAndStoppingServiceStatesCannotPermitDestructiveOperationsOrModeChanges() {
        val id = profile(group()).getLong("id")
        DataStore.serviceState = BaseService.State.Idle
        error("service_unavailable", "profiles.delete", params("id" to id, "confirm" to true))
        error("service_unavailable", "service.start", params("id" to id))
        DataStore.serviceState = BaseService.State.Stopping
        error("service_running", "service.start", params("id" to id))
        error("service_running", "settings.set", params("values" to params(Key.SERVICE_MODE to Key.MODE_VPN)))
        assertEquals(Key.MODE_PROXY, DataStore.serviceMode)
    }

    @Test
    fun tailscaleConfigurationSavesPreserveTheNodeIdentityAndProtectExitSelection() {
        val id = objectResult("profiles.create", params("groupId" to group(), "type" to ProxyEntity.TYPE_TAILSCALE, "configuration" to params("name" to "node"))).getLong("id")
        val identity = ConfigBuilderTestEnv.io { ProfileManager.getProfile(id)!!.uuid }
        objectResult("profiles.update", params("id" to id, "configuration" to params("hostname" to "fixture-node")))
        assertEquals(identity, ConfigBuilderTestEnv.io { ProfileManager.getProfile(id)!!.uuid })
        error("invalid_parameters", "profiles.update", params("id" to id, "configuration" to params("exitNode" to "100.64.0.1")))
        DataStore.serviceState = BaseService.State.Idle
        error("service_unavailable", "profiles.update", params("id" to id, "configuration" to params("hostname" to "blocked-change")))
    }

    @Test
    fun apiSavesFollowTheWireGuardBoundsOfImportsAndTheEditor() {
        val group = group()
        val key = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 1 })
        val configuration = params(
            "name" to "awg", "serverAddress" to "192.0.2.1", "serverPort" to 51820, "localAddress" to "10.7.0.2/32",
            "privateKey" to key, "peerPublicKey" to key, "jc" to 4, "jmin" to 40, "jmax" to 70,
        )
        val id = objectResult("profiles.create", params("groupId" to group, "type" to ProxyEntity.TYPE_AWG, "configuration" to configuration)).getLong("id")
        error("invalid_parameters", "profiles.create", params("groupId" to group, "type" to ProxyEntity.TYPE_AWG, "configuration" to JSONObject(configuration.toString()).put("jc", 129)))
        error("invalid_parameters", "profiles.update", params("id" to id, "configuration" to params("jmin" to 200)))
        assertEquals(40, objectResult("profiles.get", params("id" to id, "includeSecrets" to true)).getJSONObject("configuration").getInt("jmin"))
    }

    @Test
    fun permissionsRemainReadableWithoutARunningVpn() {
        val permissions = objectResult("permissions.get")
        assertEquals(35, permissions.getInt("androidSdk"))
        assertTrue(permissions.has("alwaysOn"))
        assertTrue(permissions.has("lockdown"))
        assertEquals(BaseService.State.Stopped, DataStore.serviceState)
    }

    @Test
    fun backupRestoreKeepsAVerifiedRecoveryCopy() {
        val group = group()
        val id = profile(group).getLong("id")
        val content = objectResult("backup.export", params("includeSecrets" to true))
        objectResult("profiles.update", params("id" to id, "configuration" to params("name" to "before restore")))
        val restored = objectResult("backup.restore", params("content" to content, "profiles" to true, "rules" to true, "settings" to false, "confirm" to true))
        assertTrue(restored.getBoolean("restored"))
        assertEquals("fixture", objectResult("profiles.get", params("id" to id)).getString("name"))
        val recoveryId = restored.getString("recoveryId")
        val saved = objectResult("backup.recovery", params("id" to recoveryId, "includeSecrets" to true))
        assertEquals(1, saved.getJSONArray("profiles").length())
        assertEquals(1, (result("backup.recoveries") as JSONArray).length())
        error("secrets_required", "backup.recovery", params("id" to recoveryId, "includeSecrets" to false))
        error("invalid_parameters", "backup.recovery", params("id" to "../settings.db", "includeSecrets" to true))
    }

    @Test
    fun backupRestoreKeepsOnlyTheNewestRecoveryCopies() {
        val id = profile(group()).getLong("id")
        val content = objectResult("backup.export", params("includeSecrets" to true))
        val restore = params("content" to content, "profiles" to true, "rules" to false, "settings" to false, "confirm" to true)
        // A clock set back after the first two restores, and restores within one second, keep their order.
        val directory = java.io.File(RuntimeEnvironment.getApplication().noBackupFilesDir, "api-recovery")
        val ids = (1..4).map { restoreNumber ->
            // An edit before each restore, so each copy holds different data.
            objectResult("profiles.update", params("id" to id, "configuration" to params("name" to "edit $restoreNumber")))
            objectResult("backup.restore", restore).getString("recoveryId").also { id ->
                if (restoreNumber <= 2) java.io.File(directory, "$id.json").setLastModified(System.currentTimeMillis() + 3_600_000L)
            }
        }
        val kept = result("backup.recoveries") as JSONArray
        assertEquals(4, ids.toSet().size)
        assertEquals(3, kept.length())
        assertEquals(ids.takeLast(3).toSet(), (0 until kept.length()).map { kept.getJSONObject(it).getString("id") }.toSet())
        objectResult("backup.recovery", params("id" to ids.last(), "includeSecrets" to true))
    }

    // A restore that failed without a change leaves the data as it was: its retries reuse the same copy.
    @Test
    fun failedRestoresNameTheirCopyAndUnchangedRetriesReuseIt() {
        profile(group())
        val content = objectResult("backup.export", params("includeSecrets" to true))
        val restore = params("content" to content, "profiles" to true, "rules" to false, "settings" to false, "confirm" to true)
        fun kept() = (result("backup.recoveries") as JSONArray).let { list -> (0 until list.length()).map { list.getJSONObject(it).getString("id") } }
        val db = ProfileDatabase.instance.openHelper.writableDatabase
        db.execSQL("CREATE TRIGGER refuse_restore BEFORE INSERT ON proxy_entities BEGIN SELECT RAISE(ABORT, 'refused'); END")
        val failed = try {
            (1..5).map {
                val error = response("backup.restore", restore).getJSONObject("error")
                assertEquals("restore_failed", error.getString("code"))
                Regex("id=([0-9a-f-]{36})").find(error.getString("message"))!!.groupValues[1]
            }
        } finally {
            db.execSQL("DROP TRIGGER refuse_restore")
        }
        assertEquals(1, failed.toSet().size)
        assertEquals(listOf(failed[0]), kept())
        assertEquals(failed[0], objectResult("backup.restore", restore).getString("recoveryId"))
        assertEquals(listOf(failed[0]), kept())
    }

    @Test
    fun restoresWaitForTheRestartAnAppRestoreStarted() {
        profile(group())
        val content = objectResult("backup.export", params("includeSecrets" to true))
        BackupRecovery.restartPending = true
        try {
            error("restart_pending", "backup.restore", params("content" to content, "profiles" to true, "rules" to false, "settings" to false, "confirm" to true))
        } finally {
            BackupRecovery.restartPending = false
        }
        assertEquals(0, (result("backup.recoveries") as JSONArray).length())
    }

    @Test
    fun chainValidationLoadsSharedDescendantsOnceAndStillRejectsCycles() {
        val graph = mutableMapOf<Long, ProxyEntity>()
        graph[1L] = ProxyEntity(id = 1).putBean(SOCKSBean().apply { initializeDefaultValues() })
        for (id in 2L..32L) {
            graph[id] = ProxyEntity(id = id).putBean(
                ChainBean().apply {
                    proxies = if (id == 2L) mutableListOf(1L) else mutableListOf(id - 1, id - 2)
                    initializeDefaultValues()
                },
            )
        }
        val root = ChainBean().apply {
            proxies = mutableListOf(32L)
            initializeDefaultValues()
        }
        val visits = mutableMapOf<Long, Int>()
        api.validateBean(root, lookup = { id ->
            visits[id] = visits.getOrDefault(id, 0) + 1
            graph.getValue(id)
        })
        assertEquals(graph.keys, visits.keys)
        assertTrue(visits.values.all { it == 1 })
        graph.getValue(2L).chainBean!!.proxies = mutableListOf(32L)
        assertEquals("invalid_parameters", (runCatching { api.validateBean(root, lookup = graph::getValue) }.exceptionOrNull() as ApiFailure).code)
    }

    @Test
    fun chainMutationsRejectFullConfigsButAllowCustomOutbounds() {
        val group = group()
        val hop = profile(group).getLong("id")
        val full = objectResult("profiles.create", params("groupId" to group, "type" to ProxyEntity.TYPE_CONFIG, "configuration" to params("type" to 0, "config" to "{}"))).getLong("id")
        error("invalid_parameters", "profiles.create", params("groupId" to group, "type" to ProxyEntity.TYPE_CHAIN, "configuration" to params("proxies" to JSONArray(listOf(full)))))
        val chain = objectResult("profiles.create", params("groupId" to group, "type" to ProxyEntity.TYPE_CHAIN, "configuration" to params("proxies" to JSONArray(listOf(hop))))).getLong("id")
        error("invalid_parameters", "profiles.update", params("id" to chain, "configuration" to params("proxies" to JSONArray(listOf(full)))))
        assertEquals(listOf(hop), ConfigBuilderTestEnv.io { ProfileManager.getProfile(chain)!!.chainBean!!.proxies })
        val outbound = objectResult("profiles.create", params("groupId" to group, "type" to ProxyEntity.TYPE_CONFIG, "configuration" to params("type" to 1, "config" to """{"type":"direct"}"""))).getLong("id")
        objectResult("profiles.update", params("id" to chain, "configuration" to params("proxies" to JSONArray(listOf(outbound)))))
    }

    @Test
    fun chainValidationRejectsEmptyNestedChains() {
        val empty = ProxyEntity(id = 1L).putBean(ChainBean().apply { initializeDefaultValues() })
        val root = ChainBean().apply {
            proxies = listOf(1L)
            initializeDefaultValues()
        }
        assertEquals("invalid_parameters", (runCatching { api.validateBean(root, lookup = { empty }) }.exceptionOrNull() as ApiFailure).code)
    }

    @Test
    fun replacementHandlerCannotOverlapAnAcceptedMutation() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val listener = object : GroupManager.Listener {
            override suspend fun groupAdd(group: ProxyGroup) {
                if (group.name == "paused") {
                    entered.complete(Unit)
                    release.await()
                }
            }
            override suspend fun groupUpdated(group: ProxyGroup) = Unit
            override suspend fun groupRemoved(groupId: Long) = Unit
            override suspend fun groupUpdated(groupId: Long) = Unit
        }
        GroupManager.addListener(listener)
        try {
            val accepted = async(Dispatchers.IO) { api.response("groups.create", params("name" to "paused").toString()) }
            withContext(Dispatchers.IO) { withTimeout(5000) { entered.await() } }
            val replacement = AppApi(RuntimeEnvironment.getApplication(), runtime, core)
            val rejected = withContext(Dispatchers.IO) { replacement.response("groups.create", params("name" to "overlap").toString()) }
            assertEquals("busy", rejected.getJSONObject("error").getString("code"))
            assertEquals(1, ConfigBuilderTestEnv.io { ProfileDatabase.groupDao.allGroups().size })
            release.complete(Unit)
            assertTrue(accepted.await().has("result"))
            val next = withContext(Dispatchers.IO) { replacement.response("groups.create", params("name" to "after").toString()) }
            assertTrue(next.has("result"))
        } finally {
            release.complete(Unit)
            GroupManager.removeListener(listener)
        }
    }

    @Test
    fun recentAppsSettingAppliesBothValuesWithoutAnActivityResume() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val context = RuntimeEnvironment.getApplication()
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val tasks = listOf(ShadowAppTask.newInstance(), ShadowAppTask.newInstance())
            shadowOf(manager).setAppTasks(tasks)
            for (hide in listOf(true, false)) {
                val response = withContext(Dispatchers.IO) {
                    api.response("settings.set", params("values" to params(Key.HIDE_FROM_RECENT_APPS to hide)).toString())
                }
                assertTrue(response.toString(), response.has("result"))
                assertEquals(hide, DataStore.hideFromRecentApps)
                tasks.forEach { assertEquals(hide, shadowOf(it).isExcludedFromRecents) }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun unknownIdentifiersAndInvalidTypesReturnStableErrors() {
        listOf("profiles.get", "groups.get", "profiles.select").forEach { command ->
            error("invalid_parameters", command, params("id" to "1"))
            error("invalid_parameters", command, params("id" to 1.5))
            error("invalid_parameters", command, params("id" to -1))
            error("not_found", command, params("id" to 98765))
        }
    }
}
