package com.tencent.mm.plugin.sns.storage;

public final class SnsInfo {
    private final String snsId;
    private final String userName;

    public SnsInfo(String snsId, String userName) {
        this.snsId = snsId;
        this.userName = userName;
    }

    public String getSnsId() { return snsId; }
    public String getUserName() { return userName; }
    public String getContentDesc() { return "fixture body"; }
    public int getCreateTime() { return 1_800_000_000; }
    public int getTypeFlag() { return 1; }
}
