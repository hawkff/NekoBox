package xyz.nekobyte.nekobox.debug

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.json.JSONException
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.nekobyte.nekobox.bg.fakeChild
import xyz.nekobyte.nekobox.fmt.ConfigBuilderTestEnv
import xyz.nekobyte.nekobox.ktx.Logs
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TailcatGateParentEnvTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val logSink = Logs.sink
    private val setenv = TailcatGate.setenv
    private val inheritedEnvironment = TailcatGate.inheritedEnvironment

    // Stands in for this process's environment.
    private val environment = mutableMapOf<String, String>()

    @Before
    fun setUp() {
        assumeTrue(File("/bin/sh").canExecute())
        ConfigBuilderTestEnv.reset()
        Logs.sink = {}
        TailcatGate.setenv = { name, value -> if (value == null) environment.remove(name) else environment[name] = value }
        TailcatGate.inheritedEnvironment = { environment.toMap() }
    }

    @After
    fun tearDown() {
        runBlocking { TailcatGate.handle("stop", null, null) }
        TailcatGate.setenv = setenv
        TailcatGate.inheritedEnvironment = inheritedEnvironment
        Logs.sink = logSink
    }

    private fun spec(parentEnv: Any?, present: Boolean = true): String {
        val (script, _) = folder.fakeChild("read -r line\necho '{\"event\":\"listening\"}'\nwhile read -r line; do :; done")
        val config = folder.newFile().apply { writeText("{}") }
        val spec = JSONObject().put("socket", "tailcat/gate.sock").put("config_file", config.path)
            .put("executable", script.path).put("protect", "missing")
        if (present) spec.put("parent_env", parentEnv ?: JSONObject.NULL)
        return folder.newFile().apply { writeText(spec.toString()) }.path
    }

    private fun start(spec: String) = runBlocking { TailcatGate.handle("start", spec, null) }

    @Test
    fun withoutParentEnvTheStartCarriesNoMarker() {
        val result = start(spec(null, present = false))
        assertTrue(result.startsWith("state=Listening"))
        assertFalse(result.contains("parent_env"))
    }

    @Test
    fun aMalformedControlIsRefusedNotSkipped() {
        for (malformed in listOf(null, "HTTPS_PROXY=http://127.0.0.1:9", 1)) {
            assertThrows(JSONException::class.java) { start(spec(malformed)) }
            assertNull(TailcatGate.sidecar)
        }
        assertThrows(IllegalStateException::class.java) { start(spec(JSONObject())) }
        assertNull(TailcatGate.sidecar)
        assertTrue(environment.isEmpty())
    }

    @Test
    fun aPassedControlReportsCountsOnlyAndAFailedOneStartsNothing() {
        val result = start(spec(JSONObject().put("HTTPS_PROXY", "http://127.0.0.1:9").put("TS_DEBUG", "1")))
        assertTrue(result.startsWith("state=Listening"))
        assertTrue(result.endsWith("parent_env control passed: 2 of 2 variables reach an inheriting child"))
        assertFalse(result.contains("127.0.0.1"))
        runBlocking { TailcatGate.handle("stop", null, null) }
        assertTrue(environment.isEmpty())

        // The cached environment of a real process may not take setenv: then nothing starts.
        TailcatGate.inheritedEnvironment = { emptyMap() }
        val refused = assertThrows(IllegalStateException::class.java) { start(spec(JSONObject().put("HTTPS_PROXY", "x"))) }
        assertEquals("parent_env control failed: 0 of 1 variables reach an inheriting child", refused.message)
        assertNull(TailcatGate.sidecar)
        assertTrue(environment.isEmpty())
    }
}
