package dev.jev.wechatmood.hook;

public final class MomentsSnsReflectionFixtures {
    private MomentsSnsReflectionFixtures() {}

    public static Object nested(Object snsInfo) {
        return new ObfuscatedItem(new OpaqueHolder(snsInfo));
    }

    public static Object viaGetter(Object snsInfo) {
        return new GetterItem(snsInfo);
    }

    public static final class ObfuscatedItem {
        private final OpaqueHolder q;
        private ObfuscatedItem(OpaqueHolder q) { this.q = q; }
    }

    public static final class OpaqueHolder {
        private final Object value;
        private OpaqueHolder(Object value) { this.value = value; }
    }

    public static final class GetterItem {
        private final Object info;
        private GetterItem(Object info) { this.info = info; }
        public Object getSnsInfo() { return info; }
    }
}
