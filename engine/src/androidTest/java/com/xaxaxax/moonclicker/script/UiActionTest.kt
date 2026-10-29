package com.xaxaxax.moonclicker.script

import android.app.UiAutomation
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xaxaxax.moonclicker.engine.state.EngineRunState
import com.xaxaxax.moonclicker.script.puppet.PuppetActivity
import com.xaxaxax.moonclicker.script.puppet.PuppetControl
import com.xaxaxax.moonclicker.script.puppet.PuppetRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * `ui.set_text`、`ui.focus`、`ui.submit` 對真的 system_server，作用在虛擬顯示上 puppet 的輸入框。
 * API 33 以上才跑，理由同 `ViewTreeTest`。
 */
@RunWith(AndroidJUnit4::class)
class UiActionTest {

    @get:Rule
    val env = Tier1Env(
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) UiAutomation.FLAG_DONT_USE_ACCESSIBILITY else 0,
    )

    @Before
    fun requireApi33() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
    }

    private val field = """{ desc = "${PuppetActivity.FIELD_DESCRIPTION}" }"""

    @Test
    fun set_text_writes_non_ascii_text_into_the_field() {
        val displayId = launchWithField()

        val outcome = run(displayId, """data.set("ok", ui.set_text(ui.wait($field), "中文 😀"))""")

        assertEquals(outcome.error, EngineRunState.Finished, outcome.runState)
        assertEquals(true, outcome.data["ok"])
        assertNotNull(
            "field holds \"${PuppetRecorder.current.fieldText}\"",
            PuppetRecorder.await(5_000) { it.fieldText == "中文 😀" },
        )
    }

    @Test
    fun focus_lets_later_calls_target_the_input_focus_and_submit_fires_the_editor_action() {
        val displayId = launchWithField()

        val outcome = run(
            displayId,
            """
            ui.wait($field)
            data.set("focus", ui.focus($field))
            data.set("set_text", ui.set_text(nil, "送出"))
            data.set("submit", ui.submit())
            """.trimIndent(),
        )

        assertEquals(outcome.error, EngineRunState.Finished, outcome.runState)
        listOf("focus", "set_text", "submit").forEach { assertEquals(it, true, outcome.data[it]) }
        assertNotNull(
            "puppet state ${PuppetRecorder.current}",
            PuppetRecorder.await(5_000) { it.fieldText == "送出" && it.submits == 1 },
        )
    }

    @Test
    fun a_node_from_a_closed_window_returns_false() {
        val displayId = launchWithField()
        val node = run(displayId, """data.set("node", ui.wait($field))""").data["node"] as String
        PuppetActivity.finishAndWait()

        val outcome = run(displayId, """data.set("ok", ui.set_text(json_node, "x"))""", node)

        assertEquals(outcome.error, EngineRunState.Finished, outcome.runState)
        assertEquals(false, outcome.data["ok"])
    }

    private fun launchWithField(): Int {
        PuppetControl.field = true
        val displayId = env.createDisplay()
        env.launchPuppet(displayId)
        return displayId
    }

    /** [node] 是先前 `data.set` 存下的節點 JSON，以 `json_node` 給腳本。 */
    private fun run(displayId: Int, script: String, node: String? = null) =
        LuaScriptRunner(service = env.service, displayId = displayId).use {
            val prelude = node?.let { "local json_node = { ref = ${org.json.JSONObject(it).getString("ref").luaQuoted()} }\n" }
            it.run(prelude.orEmpty() + script)
        }

    private fun String.luaQuoted() = "\"" + replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
