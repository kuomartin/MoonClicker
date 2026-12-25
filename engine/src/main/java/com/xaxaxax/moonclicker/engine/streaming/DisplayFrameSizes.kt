package com.xaxaxax.moonclicker.engine.streaming

import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import com.xaxaxax.moonclicker.IMoonClickerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/**
 * [displayId] 的影格尺寸（`getDisplaySurfaceSize`，ADR-0017），先發目前的值，VD 旋轉而尺寸改變時再發新值。
 * 讀不到（顯示器已移除）時不發。
 *
 * 實體螢幕（legacy 鏡像）只發目前的值：它的 distributor 不追蹤 rotation，`getDisplaySurfaceSize` 回報
 * 的邏輯尺寸隨手機旋轉互換，但影格內容不會跟著轉正，跟著重建 encoder 反而會把畫面拉伸。
 */
fun displayFrameSizes(
    displayManager: DisplayManager,
    service: IMoonClickerService,
    displayId: Int,
): Flow<Pair<Int, Int>> {
    val changes = callbackFlow {
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) = Unit
            override fun onDisplayRemoved(id: Int) = Unit
            override fun onDisplayChanged(id: Int) {
                if (id == displayId) trySend(Unit)
            }
        }
        displayManager.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        // 註冊之後才讀第一次，讀到之前的變化不會漏掉。
        trySend(Unit)
        awaitClose { displayManager.unregisterDisplayListener(listener) }
    }.conflate()
    return flow {
        if (service.getDisplayInfo(displayId)?.isPhysical == true) emit(Unit) else emitAll(changes)
    }
        .map { service.getDisplaySurfaceSize(displayId) }
        .filter { it.size >= 2 && it[0] > 0 && it[1] > 0 }
        .map { it[0] to it[1] }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)
}
