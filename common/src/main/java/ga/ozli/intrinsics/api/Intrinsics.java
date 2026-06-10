package ga.ozli.intrinsics.api;

import java.lang.constant.ConstantDesc;
import java.lang.constant.DynamicCallSiteDesc;

public final class Intrinsics {
    private Intrinsics() {}

    public static <T> T ldc(ConstantDesc constant) {
        throw transformNotApplied();
    }

    public static <T> T invokeDynamic(DynamicCallSiteDesc bootstrap, Object... args) {
        throw transformNotApplied();
    }

    private static IllegalStateException transformNotApplied() {
        return new IllegalStateException("Compile-time transform did not apply");
    }
}
