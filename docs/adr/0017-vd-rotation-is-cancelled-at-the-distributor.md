# VD 的方向在 distributor 消除，鏡像跟著視窗自然旋轉

VD 帶 `VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT` 時，WindowManager 會把內容轉進固定尺寸的 buffer；`GlesDistributor` 原本原封不動轉發這個 buffer，consumer（鏡像、H.264、vision）因此都要自己知道並抵銷這個旋轉（`v`）。`v` 現在改在 `GlesDistributor` 的輸出端消除：它的 GL pass 本來就在每一條輸出路徑上，加一個依 `v` 選紋理座標的變換不新增 pass、不新增 buffer copy。consumer 因此一律收到已經轉正的影格，只需要知道影格尺寸，不需要知道「旋轉」這回事。

鏡像原本另外手動反轉 `-d·90`（`d` = 主螢幕 rotation）把自己釘在面板座標，理由是避免系統的旋轉轉場動畫閃動。但 `FullscreenDisplayActivity` 早就同時宣告 `configChanges` 與 `ROTATION_ANIMATION_SEAMLESS`，真機驗證後發現這兩個機制本身就吃下了轉場成本，手動釘住是疊加在其上、不必要的第三層，直接拿掉。鏡像現在跟著視窗自然旋轉，letterbox 只需要知道 `v` 轉正後的內容自然尺寸，不再需要知道 `d`。兩項真機驗證過程見 [研究筆記](../research/vd-rotation-cancelled-at-distributor.md)。

## Consequences

`getDisplaySurfaceSize` 的語意從「建立時的 surface 尺寸常數」改成「該 VD 目前的影格尺寸」，隨 `v` 互換長寬——仍由服務一次宣告（[ADR-0012](0012-surface-size-is-owned-not-derived.md) 的原則不變）。distributor 把畫面縮放到每個 consumer surface 的尺寸，所以 VD 在執行中轉向（例如廣告 SDK 把橫式遊戲轉成直式）時，consumer 必須換成新尺寸的 surface，否則影格被拉伸成舊的長寬。三個 consumer 各自監聽 VD 的 `onDisplayChanged`，重新讀 `getDisplaySurfaceSize`：

- vision（`AImageReader`）：`ScriptHost` 記世代號，native 在 Lua 執行緒上的下一次 `vision.*`、讀 `screen`、`vision.wait` 的每一輪比對；變了就重建 reader 與 sink、換掉 `VisionMatcher` 的尺寸並丟掉舊影格，下一次比對等新 reader 的第一張。重建在 Lua 執行緒上做，比對不會碰到換到一半的狀態；`wait_until` 的 `fn` 執行期間影格固定，不在裡面重建。
- `:app` 的鏡像（`MirrorSurface`）：幾何改變時 `SurfaceView` 以 `setFixedSize` 換 buffer 尺寸，不重接 surface；distributor 每張影格都重新查 EGL surface 的尺寸設 viewport。
- H.264（`H264EncoderSink`）：在同一條 WebSocket 上以新尺寸重開 encoder，新的 SPS/PPS 加關鍵影格就是解析度改變的宣告。vscode-extension 比對 SPS 位元組，變了就先重設 JMuxer（它只採用第一組 SPS）。

consumer 收到 `onDisplayChanged` 的時間可能早於服務端 distributor 的 listener。`getDisplaySurfaceSize` 因此在回報尺寸時用同一個 rotation 同步 distributor 的轉正變換，consumer 拿到新尺寸時變換就已經對了。實體螢幕的 legacy 鏡像沒有 rotation 可追，以上都不適用。

`VisionMatcher` 的 `setRotation`/`logicalToFrame`/`frameToLogical` 三組換算與模板旋轉整段拿掉：影格即邏輯空間，[ADR-0013](0013-templates-are-logical-space.md) 的對外契約不變，只是不再需要引擎轉模板去對齊。`:app` 的 `touchTransform` 同樣只剩縮放，不用反轉 `d` 或疊 `v`。`H264EncoderSink`/vscode-extension 不需要協定層面的尺寸宣告：解析度寫在 H.264 SPS 裡。

`TextureView` 擷取路徑（縮圖、workbench MJPEG、裁切）原本會對擷取到的 bitmap 額外轉正一次，現在來源已經是轉正後的內容，該步驟拿掉；`rotateBufferBitmap`/`quarterTurnMatrix`/`rotateQuarterTurn`/`quarterTurnCoefficients` 因此整組變成死碼，一併移除。

## Status

Accepted，已實作並在 Pixel 7a/SM-A217F 真機驗證：`GlesDistributor` 的旋轉方向、不釘面板的轉場、`Tier1SpikeTest` 15 條（含 landscape/reverse-landscape 下的 vision/tap/ROI round trip）、vscode-extension 端對端播放全部驗證過。Supersedes [ADR-0014](0014-mirror-is-pinned-to-panel-coordinates.md) as of 2026-09-19。
