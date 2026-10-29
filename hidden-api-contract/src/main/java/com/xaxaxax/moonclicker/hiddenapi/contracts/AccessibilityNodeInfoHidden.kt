package com.xaxaxax.moonclicker.hiddenapi.contracts

internal val ACCESSIBILITY_NODE_INFO_HIDDEN = StubContracts(
    stubs = mapOf(
        "android.view.accessibility.AccessibilityNodeInfoHidden" to "android.view.accessibility.AccessibilityNodeInfo",
    ),
    contracts = listOf(
        MemberContract(
            owner = "android.view.accessibility.AccessibilityNodeInfo",
            member = MethodMember(name = "getSourceNodeId", returns = "long"),
        ),
    ),
)
