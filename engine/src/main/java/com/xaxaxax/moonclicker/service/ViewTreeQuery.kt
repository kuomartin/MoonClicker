package com.xaxaxax.moonclicker.service

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.app.UiAutomationConnection
import android.app.UiAutomationHidden
import android.graphics.Rect
import android.os.Binder
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfoHidden
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import com.xaxaxax.moonclicker.IMoonClickerService
import dev.rikka.tools.refine.Refine
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * 顯示器上的視窗與節點樹（#199），以這個行程（shell）自建的 UiAutomation 取得，見
 * `docs/research/view-tree-on-virtual-display.md`。
 *
 * 系統同時只允許一個 UiAutomation，所以只在有人查詢時註冊，閒置 [IDLE_RELEASE_MS] 後釋放，
 * 把位置讓給 instrumentation 測試或 `uiautomator`。註冊帶 `FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES`，
 * 不停用使用者的無障礙服務。
 */
internal class ViewTreeQuery {
    private val handler by lazy { Handler(HandlerThread("ViewTreeQuery").apply { start() }.looper) }
    private var automation: UiAutomation? = null
    private val release = Runnable { close() }

    /**
     * [displayId] 上的視窗，最上層的在前，JSON 陣列。欄位見 `docs/lua-api.md` 的 `ui`。
     *
     * @throws UnsupportedOperationException API 30 以下：`getWindowsOnAllDisplays` 是 API 30。
     * @throws IllegalStateException 已有別的 UiAutomation（instrumentation、`uiautomator`）註冊，或查詢失敗。
     */
    @Synchronized
    fun dump(displayId: Int): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            throw UnsupportedOperationException("view tree requires Android 11 (API 30)")
        }
        return session("getViewTree($displayId)") { JSONArray(windows(displayId).map(::window)).toString() }
    }

    /**
     * 對 [displayId] 上 [ref]（[dump] 節點的 `ref`）指到的節點執行 [action]
     * （`IMoonClickerService.UI_ACTION_*`）；[ref] 為 null 時對有輸入焦點的節點。
     * 找不到節點或 app 拒絕動作回 false。例外同 [dump]，另外 [action] 未知、[ref] 格式不對、
     * `UI_ACTION_SET_TEXT` 沒給 [text] 時拋 IllegalArgumentException。
     */
    @Synchronized
    fun perform(displayId: Int, ref: String?, action: Int, text: String?): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            throw UnsupportedOperationException("view tree requires Android 11 (API 30)")
        }
        val (actionId, arguments) = when (action) {
            IMoonClickerService.UI_ACTION_SET_TEXT -> {
                requireNotNull(text) { "UI_ACTION_SET_TEXT requires text" }
                AccessibilityNodeInfo.ACTION_SET_TEXT to Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
            }
            IMoonClickerService.UI_ACTION_FOCUS -> AccessibilityNodeInfo.ACTION_FOCUS to null
            IMoonClickerService.UI_ACTION_SUBMIT -> AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id to null
            else -> throw IllegalArgumentException("unknown ui action $action")
        }
        val target = ref?.let(::parseRef)
        return session("performUiAction($displayId, $ref, $action)") {
            val node = if (target == null) inputFocus(displayId) else find(displayId, target.first, target.second)
            node?.performAction(actionId, arguments) ?: false
        }
    }

    /**
     * 執行 [block]；失敗時釋放連線（可能已經壞了，下次重新註冊）並轉成 binder 能傳的例外。
     * 不論成敗都重新計時閒置釋放。
     */
    private fun <T> session(what: String, block: () -> T): T {
        handler.removeCallbacks(release)
        try {
            return block()
        } catch (t: Throwable) {
            Timber.w(t, "$what failed")
            close()
            throw t.toBinderException(what.substringBefore('('))
        } finally {
            handler.postDelayed(release, IDLE_RELEASE_MS)
        }
    }

    @Synchronized
    fun close() {
        val current = automation ?: return
        automation = null
        runCatching { asSelf { Refine.unsafeCast<UiAutomationHidden>(current).disconnect() } }
            .onFailure { Timber.w(it, "UiAutomation.disconnect failed") }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun windows(displayId: Int): List<AccessibilityWindowInfo> {
        automation?.let { return it.windowsOnAllDisplays.get(displayId).orEmpty() }

        val connected = connect()
        automation = connected
        // 剛註冊時系統還沒開始追蹤視窗，前幾次會拿到空的。
        val deadline = SystemClock.uptimeMillis() + FIRST_WINDOWS_TIMEOUT_MS
        while (true) {
            val windows = connected.windowsOnAllDisplays.get(displayId).orEmpty()
            if (windows.isNotEmpty() || SystemClock.uptimeMillis() >= deadline) return windows
            SystemClock.sleep(FIRST_WINDOWS_POLL_MS)
        }
    }

    /** 視窗由上而下，取第一個有輸入焦點的節點。不用 `UiAutomation.findFocus`：它跟著頂層焦點顯示器走。 */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun inputFocus(displayId: Int): AccessibilityNodeInfo? =
        windows(displayId).firstNotNullOfOrNull { it.root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }

    /** 視窗關掉或節點已不在樹上時回 null。 */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun find(displayId: Int, windowId: Int, sourceNodeId: Long): AccessibilityNodeInfo? {
        val root = windows(displayId).firstOrNull { it.id == windowId }?.root ?: return null
        val pending = ArrayDeque(listOf(root))
        var budget = MAX_NODES
        while (pending.isNotEmpty() && budget-- > 0) {
            val node = pending.removeFirst()
            if (node.sourceNodeId == sourceNodeId) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let(pending::addLast)
        }
        return null
    }

    private fun connect(): UiAutomation = asSelf {
        val hidden = UiAutomationHidden(handler.looper, UiAutomationConnection())
        hidden.connect(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val connected = Refine.unsafeCast<UiAutomation>(hidden)
        try {
            connected.serviceInfo = connected.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
        } catch (t: Throwable) {
            runCatching { hidden.disconnect() }
            throw t
        }
        connected
    }

    /**
     * 以這個行程（shell）的身分執行。`UiAutomationConnection` 記下 connect 時的呼叫者 UID，
     * disconnect 必須同一個 UID：在 binder 呼叫裡註冊會記成 App 的 UID，之後閒置釋放
     * 從自己的執行緒 disconnect 就被拒，系統端的註冊留著，下次 connect 一律 already registered。
     */
    private inline fun <T> asSelf(block: () -> T): T {
        val identity = Binder.clearCallingIdentity()
        try {
            return block()
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun window(window: AccessibilityWindowInfo): JSONObject {
        val root = window.root
        return JSONObject().apply {
            put("type", windowType(window.type))
            window.title?.let { put("title", it.toString()) }
            root?.packageName?.let { put("package", it.toString()) }
            root?.let { put("root", node(it, depth = 0, budget = intArrayOf(MAX_NODES))) }
        }
    }

    /** [budget] 是整個視窗剩下可走的節點數，超過就不再往下走。 */
    private fun node(node: AccessibilityNodeInfo, depth: Int, budget: IntArray): JSONObject {
        budget[0]--
        val bounds = Rect().also(node::getBoundsInScreen)
        val json = JSONObject().apply {
            node.className?.let { put("class", it.toString()) }
            node.text?.let { put("text", it.toString()) }
            node.viewIdResourceName?.let { put("id", it) }
            node.contentDescription?.let { put("desc", it.toString()) }
            put("ref", "${node.windowId}:${node.sourceNodeId}")
            put("x", bounds.left)
            put("y", bounds.top)
            put("w", bounds.width())
            put("h", bounds.height())
            put("cx", bounds.centerX())
            put("cy", bounds.centerY())
            put("clickable", node.isClickable)
            put("long_clickable", node.isLongClickable)
            put("checkable", node.isCheckable)
            put("checked", node.isChecked)
            put("enabled", node.isEnabled)
            put("focusable", node.isFocusable)
            put("focused", node.isFocused)
            put("selected", node.isSelected)
            put("scrollable", node.isScrollable)
            put("editable", node.isEditable)
            put("visible", node.isVisibleToUser)
        }
        val children = JSONArray()
        if (depth < MAX_DEPTH) {
            for (i in 0 until node.childCount) {
                if (budget[0] <= 0) {
                    Timber.w("view tree truncated at $MAX_NODES nodes")
                    break
                }
                node.getChild(i)?.let { children.put(node(it, depth + 1, budget)) }
            }
        }
        json.put("children", children)
        return json
    }

    private fun windowType(type: Int): String = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "application"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "input_method"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "accessibility_overlay"
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "split_screen_divider"
        else -> "unknown"
    }

    /** `"<windowId>:<sourceNodeId>"`，見 [node]。 */
    private fun parseRef(ref: String): Pair<Int, Long> {
        val windowId = ref.substringBefore(':', "").toIntOrNull()
        val sourceNodeId = ref.substringAfter(':', "").toLongOrNull()
        require(windowId != null && sourceNodeId != null) { "malformed ui node ref \"$ref\"" }
        return windowId to sourceNodeId
    }

    private val AccessibilityNodeInfo.sourceNodeId: Long
        get() = Refine.unsafeCast<AccessibilityNodeInfoHidden>(this).sourceNodeId

    private companion object {
        const val IDLE_RELEASE_MS = 30_000L
        const val FIRST_WINDOWS_TIMEOUT_MS = 1_000L
        const val FIRST_WINDOWS_POLL_MS = 50L
        const val MAX_NODES = 5_000
        const val MAX_DEPTH = 64
    }
}
