package com.tencent.mm.plugin.sns.ui;

/** The adapter type name verified in WeChat 8.0.78. */
public final class vp {
    public int loads;
    public String lastCursor;

    public void O(String cursor) {
        loads++;
        lastCursor = cursor;
    }
}
