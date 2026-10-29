package android.view.accessibility;

import dev.rikka.tools.refine.RefineAs;

@RefineAs(AccessibilityNodeInfo.class)
public class AccessibilityNodeInfoHidden {
    /** 節點在所屬視窗裡的 id；與 {@link AccessibilityNodeInfo#getWindowId()} 一起唯一識別一個節點。 */
    public long getSourceNodeId() {
        throw new RuntimeException("Stub!");
    }
}
