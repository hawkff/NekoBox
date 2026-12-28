package xyz.nekobyte.nekobox.fmt

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Bundle
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import libcore.Libcore
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.bg.NekoBoxConnection
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.fmt.v2ray.VMessBean
import xyz.nekobyte.nekobox.net.LocalResolverImpl
import java.util.Locale

/** Opt in on an isolated install with engineBenchmark=true and the live peer's realityPort and realityPublicKey. */
@RunWith(AndroidJUnit4::class)
class EngineBenchmarkDeviceTest {
    @Test(timeout = 100_000)
    fun visionRealityGoodput() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("engineBenchmark") == "true")
        val port = requireNotNull(args.getString("realityPort")).toInt()
        require(port in 1024..65535)
        val publicKey = requireNotNull(args.getString("realityPublicKey"))
        require(publicKey.matches(Regex("[A-Za-z0-9_-]{43}")))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val connection = NekoBoxConnection(NekoBoxConnection.CONNECTION_ID_SHORTCUT)
        runBlocking(Dispatchers.IO) {
            try {
                // Bind for socket protection without starting a tunnel.
                withContext(Dispatchers.Main) {
                    connection.connect(context, null)
                    withTimeout(10_000) { while (connection.service == null) delay(50) }
                }
                // Reverse the order for the second pair to balance warm caches and thermal drift.
                val pair = listOf(Key.ENGINE_XRAY_ONLY, Key.ENGINE_SING_BOX)
                (pair + pair.reversed()).forEachIndexed { index, engine ->
                    check(connection.service?.stoppedWithoutTunnel() == true)
                    val result = measure(context, engine, port, publicKey)
                    check(connection.service?.stoppedWithoutTunnel() == true)
                    instrumentation.sendStatus(
                        1,
                        Bundle().apply {
                            putString("stream", "engineBenchmark round=${index + 1} engine=$engine $result\n")
                        },
                    )
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) { connection.disconnect(context) }
            }
        }
    }

    private suspend fun measure(context: Context, engine: String, port: Int, publicKey: String): String {
        val profile = ProxyEntity().putBean(
            VMessBean().apply {
                name = "vision-peer"
                serverAddress = LOCALHOST
                serverPort = port
                alterId = -1
                uuid = "00000000-0000-4000-8000-000000000001"
                encryption = "xtls-rprx-vision"
                security = "tls"
                sni = "peer.test"
                realityPubKey = publicKey
                realityShortId = "0123456789abcdef"
                initializeDefaultValues()
            },
        )
        val config = buildConfig(profile, forTest = true, engine = engine)
        val root = JSONObject(config.config)
        val tag = root.getJSONObject("route").getString("final")
        check(tag == config.profileTagMap[profile.id] && tag == "vision-peer")
        check(root.getJSONArray("inbounds").length() == 0)
        val outbounds = root.getJSONArray("outbounds")
        val outbound = (0 until outbounds.length()).map(outbounds::getJSONObject).single { it.optString("tag") == tag }
        val type = outbound.getString("type")
        check(type == if (engine == Key.ENGINE_XRAY_ONLY) "xray-vless" else "vless")
        check(outbound.getString("server") == LOCALHOST && outbound.getInt("server_port") == port && !outbound.has("detour"))
        check(outbound.getString("flow") == "xtls-rprx-vision")
        if (engine == Key.ENGINE_XRAY_ONLY) {
            val stream = outbound.getJSONObject("xray_stream")
            check(stream.getString("security") == "reality" && stream.getJSONObject("realitySettings").getString("publicKey") == publicKey)
        } else {
            val reality = outbound.getJSONObject("tls").getJSONObject("reality")
            check(reality.getBoolean("enabled") && reality.getString("public_key") == publicKey)
        }

        // FetchText opens a fresh connection per GET. Count only complete, verified ASCII bodies, not headers.
        val expected = publicKey.padEnd(64 * 1024, 'x')
        val box = Libcore.newSingBoxInstance(config.config, LocalResolverImpl)
        try {
            box.start()
            fun fetch() {
                check(Libcore.fetchText(box, "http://$LOCALHOST:9/benchmark", 5_000) == expected) { "Wrong benchmark response" }
            }
            fetch() // Warm up outside the measured interval.
            val pssBefore = Debug.getPss()
            val before = battery(context)
            var requests = 0L
            val cpuStart = Process.getElapsedCpuTime()
            val start = SystemClock.elapsedRealtime()
            do {
                currentCoroutineContext().ensureActive()
                fetch()
                requests++
            } while (SystemClock.elapsedRealtime() - start < 8_000)
            val elapsed = SystemClock.elapsedRealtime() - start
            val cpu = Process.getElapsedCpuTime() - cpuStart
            val after = battery(context)
            val pssAfter = Debug.getPss()
            val bytes = requests * expected.length
            val mbps = String.format(Locale.ROOT, "%.3f", bytes * 8.0 / elapsed / 1000)
            return "tag=$tag outbound=$type requests=$requests bytes=$bytes elapsedMs=$elapsed goodputMbps=$mbps " +
                "processCpuMs=$cpu pssBeforeKiB=$pssBefore pssAfterKiB=$pssAfter " +
                "batteryBefore=${before.state} batteryAfter=${after.state} " +
                "deviceCurrentBeforeUa=${before.current} deviceCurrentAfterUa=${after.current} " +
                "deviceChargeBeforeUah=${before.charge} deviceChargeAfterUah=${after.charge} " +
                "deviceDischargeUah=${before.dischargeTo(after)}"
        } finally {
            box.close()
        }
    }

    private data class Battery(val state: String, val charge: Long?, val current: Long?) {
        // Device-wide counters can be coarse or rise under USB power. Neither implies zero app energy.
        fun dischargeTo(end: Battery): String = when {
            state != "discharging" || end.state != "discharging" -> "unavailable"
            charge == null || end.charge == null -> "unsupported"
            charge == end.charge -> "unchanged"
            charge < end.charge -> "increased"
            else -> (charge - end.charge).toString()
        }
    }

    private fun battery(context: Context): Battery {
        val manager = context.getSystemService(BatteryManager::class.java)
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val state = when {
            status == BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
            plugged > 0 -> "plugged"
            plugged == 0 && status == BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
            else -> "unknown"
        }
        fun property(id: Int) = manager?.getLongProperty(id)?.takeUnless { it == Long.MIN_VALUE || it == Int.MIN_VALUE.toLong() }
        return Battery(
            state,
            property(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)?.takeIf { it > 0 },
            property(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW),
        )
    }
}
