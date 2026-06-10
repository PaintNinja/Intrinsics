package ga.ozli.intrinsics.compilerplugin;

import org.intellij.lang.annotations.Language;

final class IntrinsicsCompilerPluginFixtures {
    private IntrinsicsCompilerPluginFixtures() {}

    @Language("Java")
    static final String POINT_SOURCE = """
            public record Point(int x, int y) {
                public static Point fromPacked(long packed) {
                    return new Point((int) (packed >>> 32), (int) packed);
                }
            }
            """;

    @Language("Java")
    static final String INDY_HELPERS_SOURCE = """
            import java.lang.invoke.CallSite;
            import java.lang.invoke.ConstantCallSite;
            import java.lang.invoke.MethodHandle;
            import java.lang.invoke.MethodHandles;
            import java.lang.invoke.MethodType;

            public final class IndyHelpers {
                private IndyHelpers() {}

                public static CallSite bootstrap(MethodHandles.Lookup lookup, String name, MethodType type, MethodHandle target) throws Throwable {
                    return new ConstantCallSite(target.asType(type));
                }

                public static Object returnObject(Object value) {
                    return value;
                }

                public static Object[] returnArray(Object[] value) {
                    return value;
                }
            }
            """;
}
