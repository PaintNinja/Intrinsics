package ga.ozli.intrinsics.compilerplugin;

import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.Test;

import java.lang.constant.ClassDesc;

import static com.google.testing.compile.CompilationSubject.assertThat;
import static ga.ozli.intrinsics.compilerplugin.CompileTestHelper.*;
import static ga.ozli.intrinsics.compilerplugin.IntrinsicsCompilerPluginFixtures.*;
import static java.lang.constant.ConstantDescs.*;
import static org.junit.jupiter.api.Assertions.*;

@NullMarked
class LdcIntrinsicRewriteTest {
    @Test
    void rewritesLiveToDescAliasAndRemovesProducerChain() throws Exception {
        var testCase = CompileTestHelper.compile(
                CompileTestHelper.sampleSource("""
                        var liveToDescInteger = Integer.valueOf(3).describeConstable().orElseThrow();
                        var liveToDescIntegerAlias = liveToDescInteger;
                        return (Integer) Intrinsics.ldc(liveToDescIntegerAlias);
                        """)
        );

        assertThat(testCase.compilation()).succeeded();
        assertEquals(3, testCase.call());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
    }

    @Test
    void supportsChainedIntrinsicsInsideDynamicConstantBuilders() throws Exception {
        var testCase = CompileTestHelper.compile(
                CompileTestHelper.javaSource("Point", POINT_SOURCE),
                CompileTestHelper.sampleSource("""
                        var pointClass = ClassDesc.of("Point");
                        MethodHandleDesc packedPointFactory = Intrinsics.ldc(MethodHandleDesc.ofMethod(
                                DirectMethodHandleDesc.Kind.STATIC,
                                pointClass,
                                "fromPacked",
                                MethodTypeDesc.of(pointClass, CD_long)
                        ));
                        return Intrinsics.ldc(DynamicConstantDesc.ofNamed(
                                BSM_INVOKE,
                                "packedPoint",
                                pointClass,
                                packedPointFactory,
                                0x0000000100000002L
                        ));
                        """)
        );

        assertThat(testCase.compilation()).succeeded();
        var result = testCase.call();
        assertNotNull(result);
        assertEquals("Point[x=1, y=2]", result.toString());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertNoMethodCall(methodCode, CD_MethodHandleDesc, "ofMethod");
        assertNoMethodCall(methodCode, CD_DynamicConstantDesc, "ofNamed");
    }

    @Test
    void rewritesSimpleLdcWithPrimitiveValue() throws Exception {
        var testCase = CompileTestHelper.compile("return (Integer) Intrinsics.ldc(5);");

        assertThat(testCase.compilation()).succeeded();
        assertEquals(5, testCase.call());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
    }

    @Test
    void rewritesLdcWithStringLiteral() throws Exception {
        var testCase = CompileTestHelper.compile("""
                return (String) Intrinsics.ldc("Hello, world!");
                """);

        assertThat(testCase.compilation()).succeeded();
        assertEquals("Hello, world!", testCase.call());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
    }

    @Test
    void rewritesLdcWithClassDesc() throws Exception {
        var testCase = CompileTestHelper.compile("""
                var pointClass = ClassDesc.of("java.lang.String");
                return (Class<?>) Intrinsics.ldc(pointClass);
                """);

        assertThat(testCase.compilation()).succeeded();
        assertEquals(String.class, testCase.call());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
    }

    /// Tests that arbitrary DynamicConstantDesc objects can be fed to Intrinsics#ldc and turned into CONDY as long as
    /// all inputs are constants. The resulting bytecode should be
    /// `ldc condy[ConstantBootstraps::invoke(pointClass, pointCtor, 1, 2)Point]` with no calls to the producer methods
    /// or Intrinsics::ldc.
    @Test
    void rewritesLdcWithDynamicConstantDescUsingBsmInvoke() throws Exception {
        var testCase = CompileTestHelper.compile(
                CompileTestHelper.javaSource("Point", POINT_SOURCE),
                CompileTestHelper.sampleSource("""
                        var pointClass = ClassDesc.of("Point");
                        var pointCtor = MethodHandleDesc.ofConstructor(pointClass, CD_int, CD_int);
                        return Intrinsics.ldc(DynamicConstantDesc.ofNamed(
                                BSM_INVOKE,
                                "point",
                                pointClass,
                                pointCtor,
                                1,
                                2
                        ));
                        """)
        );

        assertThat(testCase.compilation()).succeeded();
        var result = testCase.call();
        assertNotNull(result);
        assertEquals("Point[x=1, y=2]", result.toString());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertNoMethodCall(methodCode, CD_MethodHandleDesc, "ofConstructor");
        assertNoMethodCall(methodCode, CD_DynamicConstantDesc, "ofNamed");
        assertTrue(hasConstantDynamic(methodCode), "expected condy for DynamicConstantDesc input");
    }

    @Test
    void rewritesLdcWithExplicitReferenceCastAtLinkTime() throws Exception {
        var testCase = CompileTestHelper.compile(
                CompileTestHelper.javaSource("Foo", "public class Foo {}"),
                CompileTestHelper.javaSource("Bar", "public final class Bar extends Foo {}"),
                CompileTestHelper.sampleSource("""
                        var fooClass = ClassDesc.of("Foo");
                        var barClass = ClassDesc.of("Bar");
                        var barCtor = MethodHandleDesc.ofConstructor(barClass);
                        return (Bar) Intrinsics.ldc(DynamicConstantDesc.ofNamed(
                                BSM_INVOKE,
                                "bar",
                                fooClass,
                                barCtor
                        ));
                        """)
        );

        assertThat(testCase.compilation()).succeeded();
        var result = testCase.call();
        assertNotNull(result);
        assertEquals("Bar", result.getClass().getSimpleName());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertNoMethodCall(methodCode, CD_MethodHandleDesc, "ofConstructor");
        assertNoMethodCall(methodCode, CD_DynamicConstantDesc, "ofNamed");
        assertTrue(hasExplicitCastConstantDynamic(methodCode, ClassDesc.of("Bar")), "expected narrowed Bar cast to be emitted as explicit-cast condy");
        assertFalse(hasCheckcast(methodCode, ClassDesc.of("Bar")), "expected Bar CHECKCAST to be folded into condy");
    }

    @Test
    void rewritesLdcWithContextualReferenceNarrowingAtLinkTime() throws Exception {
        var testCase = CompileTestHelper.compile(
                CompileTestHelper.javaSource("Foo", "public class Foo {}"),
                CompileTestHelper.javaSource("Bar", "public final class Bar extends Foo {}"),
                CompileTestHelper.sampleSource("""
                        var fooClass = ClassDesc.of("Foo");
                        var barClass = ClassDesc.of("Bar");
                        var barCtor = MethodHandleDesc.ofConstructor(barClass);
                        Bar bar = Intrinsics.ldc(DynamicConstantDesc.ofNamed(
                                BSM_INVOKE,
                                "bar",
                                fooClass,
                                barCtor
                        ));
                        return bar;
                        """)
        );

        assertThat(testCase.compilation()).succeeded();
        var result = testCase.call();
        assertNotNull(result);
        assertEquals("Bar", result.getClass().getSimpleName());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertTrue(hasExplicitCastConstantDynamic(methodCode, ClassDesc.of("Bar")), "expected inferred Bar target to be emitted as explicit-cast condy");
        assertFalse(hasCheckcast(methodCode, ClassDesc.of("Bar")), "expected inferred Bar CHECKCAST to be folded into condy");
    }

    @Test
    void rewritesNullDynamicConstantReferenceCastAtLinkTime() throws Exception {
        var testCase = CompileTestHelper.compile(
                CompileTestHelper.javaSource("Foo", "public class Foo {}"),
                CompileTestHelper.javaSource("Bar", "public final class Bar extends Foo {}"),
                CompileTestHelper.sampleSource("""
                        var fooClass = ClassDesc.of("Foo");
                        return (Bar) Intrinsics.ldc(DynamicConstantDesc.ofCanonical(
                                BSM_NULL_CONSTANT,
                                DEFAULT_NAME,
                                fooClass,
                                new ConstantDesc[0]
                        ));
                        """)
        );

        assertThat(testCase.compilation()).succeeded();
        assertNull(testCase.call());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertNoMethodCall(methodCode, CD_DynamicConstantDesc, "ofCanonical");
        assertTrue(hasExplicitCastConstantDynamic(methodCode, ClassDesc.of("Bar")), "expected null condy cast to Bar to be emitted via explicit-cast condy");
        assertFalse(hasCheckcast(methodCode, ClassDesc.of("Bar")), "expected null cast CHECKCAST to be folded into condy");
    }

    @Test
    void rewritesLdcWithSourceLocalClassDescribeConstableAlias() throws Exception {
        var testCase = CompileTestHelper.compile(
                CompileTestHelper.javaSource("Point", POINT_SOURCE),
                CompileTestHelper.sampleSource("""
                        var pointClass = Point.class.describeConstable().orElseThrow();
                        return ((Class<?>) Intrinsics.ldc(pointClass)).getName();
                        """)
        );

        assertThat(testCase.compilation()).succeeded();
        assertEquals("Point", testCase.call());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertNoMethodCall(methodCode, CD_ConstantDesc, "describeConstable");
        assertNoMethodCall(methodCode, CD_Optional, "orElseThrow");
    }

    @Test
    void rewritesLdcWithMultipleDynamicConstantDesc() throws Exception {
        var testCase = CompileTestHelper.compile(
                CompileTestHelper.javaSource("NullablePoint", """
                        import org.jspecify.annotations.Nullable;
                
                        public record NullablePoint(@Nullable Integer x, int y) {}
                """),
                CompileTestHelper.sampleSource("""
                        var pointClassDesc = NullablePoint.class.describeConstable().orElseThrow();
                        var pointCtor = MethodHandleDesc.ofConstructor(pointClassDesc, CD_Integer, CD_int);
                        return Intrinsics.ldc(DynamicConstantDesc.ofNamed(
                                BSM_INVOKE,
                                "point",
                                pointClassDesc,
                                pointCtor,
                                DynamicConstantDesc.ofCanonical(
                                        BSM_NULL_CONSTANT,
                                        DEFAULT_NAME,
                                        CD_Integer,
                                        new ConstantDesc[0]
                                ),
                                1
                        ));
                        """)
        );

        assertThat(testCase.compilation()).succeeded();
        var result = testCase.call();
        assertNotNull(result);
        assertEquals("NullablePoint[x=null, y=1]", result.toString());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertNoMethodCall(methodCode, CD_MethodHandleDesc, "ofConstructor");
        assertNoMethodCall(methodCode, CD_DynamicConstantDesc, "ofCanonical");
        assertTrue(hasConstantDynamic(methodCode), "expected nested condy to be emitted");
    }

    @Test
    void rewritesLdcWithNestedDynamicConstantDescArrayInitializerAlias() throws Exception {
        var testCase = CompileTestHelper.compile(
                CompileTestHelper.javaSource("NullablePoint", """
                        import org.jspecify.annotations.Nullable;

                        public record NullablePoint(@Nullable Integer x, int y) {}
                """),
                CompileTestHelper.sampleSource("""
                        var pointClassDesc = NullablePoint.class.describeConstable().orElseThrow();
                        var pointCtor = MethodHandleDesc.ofConstructor(pointClassDesc, CD_Integer, CD_int);
                        var bootstrapArgs = new ConstantDesc[] {
                                pointCtor,
                                DynamicConstantDesc.ofCanonical(
                                        BSM_NULL_CONSTANT,
                                        DEFAULT_NAME,
                                        CD_Integer,
                                        new ConstantDesc[0]
                                ),
                                1
                        };
                        return Intrinsics.ldc(DynamicConstantDesc.ofNamed(
                                BSM_INVOKE,
                                "point",
                                pointClassDesc,
                                bootstrapArgs
                        ));
                        """)
        );

        assertThat(testCase.compilation()).succeeded();
        var result = testCase.call();
        assertNotNull(result);
        assertEquals("NullablePoint[x=null, y=1]", result.toString());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertNoMethodCall(methodCode, CD_DynamicConstantDesc, "ofNamed");
        assertNoMethodCall(methodCode, CD_DynamicConstantDesc, "ofCanonical");
        assertTrue(hasConstantDynamic(methodCode), "expected aliased bootstrap args to still fold into condy");
    }

    @Test
    void rewritesLdcWithExplicitVarargsArrayAlias() throws Exception {
        var testCase = CompileTestHelper.compile("""
                var bootstrapArgs = new ConstantDesc[0];
                return Intrinsics.ldc(DynamicConstantDesc.ofCanonical(
                        BSM_NULL_CONSTANT,
                        DEFAULT_NAME,
                        CD_Integer,
                        bootstrapArgs
                ));
                """);

        assertThat(testCase.compilation()).succeeded();
        assertTrue(testCase.call() == null);

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertNoMethodCall(methodCode, CD_DynamicConstantDesc, "ofCanonical");
        assertTrue(hasConstantDynamic(methodCode), "expected canonical null constant to be emitted as condy");
    }

    @Test
    void rejectsLdcWithReassignedConstantDescLocal() {
        var testCase = CompileTestHelper.compile("""
                var pointClass = ClassDesc.of("java.lang.String");
                pointClass = ClassDesc.of("java.lang.Integer");
                return Intrinsics.ldc(pointClass);
                """);

        assertThat(testCase.compilation()).failed();
        assertThat(testCase.compilation()).hadErrorContaining("Argument to Intrinsics.ldc(...) must be constant or effectively final");
    }

    /// Tests that a live value converted to desc constant expression is recognised and the producer chain removed.
    /// The resulting bytecode should be `ldc condy[ConstantBootstraps::invoke(Integer::valueOf(42)Integer]`
    @Test
    void rewritesLdcWithDirectLiveToDesc() throws Exception {
        var testCase = CompileTestHelper.compile("""
                var liveToDescInteger = Integer.valueOf(42).describeConstable().orElseThrow();
                return (Integer) Intrinsics.ldc(liveToDescInteger);
                """);

        assertThat(testCase.compilation()).succeeded();
        assertEquals(42, testCase.call());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertNoMethodCall(methodCode, CD_Integer, "valueOf");
        assertNoMethodCall(methodCode, CD_ConstantDesc, "describeConstable");
        assertNoMethodCall(methodCode, CD_Optional, "orElseThrow");
        assertTrue(hasConstantDynamic(methodCode), "expected live-to-desc wrapper load to become condy");
    }

    @Test
    void rewritesLdcWithDirectLiveToDescUsingOptionalGet() throws Exception {
        var testCase = CompileTestHelper.compile("""
                var liveToDescInteger = Integer.valueOf(41).describeConstable().get();
                return (Integer) Intrinsics.ldc(liveToDescInteger);
                """);

        assertThat(testCase.compilation()).succeeded();
        assertEquals(41, testCase.call());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertNoMethodCall(methodCode, CD_Integer, "valueOf");
        assertNoMethodCall(methodCode, CD_ConstantDesc, "describeConstable");
        assertNoMethodCall(methodCode, CD_Optional, "get");
        assertTrue(hasConstantDynamic(methodCode), "expected Optional.get live-to-desc path to become condy");
    }

    /// Tests that the liveToDescInteger producer chain is removed. The resulting bytecode should be `ldc 42` into
    /// the intVal variable, then autoboxed to Integer on the return statement. The call to Intrinsics::ldc is removed.
    @Test
    void rewritesLdcWithDirectLiveToDescAsPrimitive() throws Exception {
        var testCase = CompileTestHelper.compile("""
                var liveToDescInteger = Integer.valueOf(42).describeConstable().orElseThrow();
                int intVal = (int) Intrinsics.ldc(liveToDescInteger);
                return intVal;
                """);

        assertThat(testCase.compilation()).succeeded();
        assertEquals(42, testCase.call());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertNoMethodCall(methodCode, CD_ConstantDesc, "describeConstable");
        assertNoMethodCall(methodCode, CD_Optional, "orElseThrow");
        assertNoMethodCall(methodCode, CD_Integer, "intValue");
    }

    /// Tests that direct autoboxing is accounted for. The resulting bytecode should be
    /// `ldc condy[ConstantBootstraps::invoke(Short::valueOf(short)Short],condy[ConstantBootstraps::explicitCast(42)short])Short]`
    /// which means it saw Short (as desc) -> int with cast to short -> autobox to Short and turned it into CONDYs for
    /// the whole process.
    @Test
    void rewritesLdcWithDirectLiveShortToDesc() throws Exception {
        var testCase = CompileTestHelper.compile("""
                var liveToDescShort = Short.valueOf((short) 42).describeConstable().orElseThrow();
                return (short) Intrinsics.ldc(liveToDescShort);
                """);

        assertThat(testCase.compilation()).succeeded();
        assertEquals((short) 42, testCase.call());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertNoMethodCall(methodCode, CD_Short, "valueOf");
        assertNoMethodCall(methodCode, CD_ConstantDesc, "describeConstable");
        assertNoMethodCall(methodCode, CD_Optional, "orElseThrow");
        assertNoMethodCall(methodCode, CD_Short, "shortValue");
    }

    @Test
    void rewritesLdcWithDirectLiveCharacterToDescAsPrimitive() throws Exception {
        var testCase = CompileTestHelper.compile("""
                var liveToDescCharacter = Character.valueOf('Z').describeConstable().orElseThrow();
                return (char) Intrinsics.ldc(liveToDescCharacter);
                """);

        assertThat(testCase.compilation()).succeeded();
        assertEquals('Z', testCase.call());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertNoMethodCall(methodCode, CD_Character, "valueOf");
        assertNoMethodCall(methodCode, CD_ConstantDesc, "describeConstable");
        assertNoMethodCall(methodCode, CD_Optional, "orElseThrow");
        assertNoMethodCall(methodCode, CD_Character, "charValue");
    }
}
