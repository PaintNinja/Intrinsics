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
class InvokeDynamicIntrinsicRewriteTest {
    @Test
    void supportsChainedIntrinsicsInsideInvokeDynamicBuilders() throws Exception {
        var testCase = CompileTestHelper.compile("""
                return Intrinsics.invokeDynamic(
                        DynamicCallSiteDesc.of(
                                ConstantDescs.ofCallsiteBootstrap(
                                        StringConcatFactory.class.describeConstable().orElseThrow(),
                                        "makeConcatWithConstants",
                                        CD_CallSite,
                                        CD_String,
                                        CD_Object.arrayType()
                                ),
                                DEFAULT_NAME,
                                MethodTypeDesc.of(CD_String, CD_Class),
                                "Hello \u0001"
                        ),
                        Intrinsics.ldc(CD_Integer)
                );
                """);
        assertThat(testCase.compilation()).succeeded();
        assertEquals("Hello " + Integer.class, testCase.call());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "invokeDynamic");
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertTrue(CompileTestHelper.hasInvokeDynamic(methodCode), "expected invokedynamic instruction to be emitted");
    }

    @Test
    void supportsFixedArityNestedPrimitiveLdcInsideInvokeDynamicBuilders() throws Exception {
        var testCase = CompileTestHelper.compile("""
                return Intrinsics.invokeDynamic(
                        DynamicCallSiteDesc.of(
                                ConstantDescs.ofCallsiteBootstrap(
                                        StringConcatFactory.class.describeConstable().orElseThrow(),
                                        "makeConcatWithConstants",
                                        CD_CallSite,
                                        CD_String,
                                        CD_Object.arrayType()
                                ),
                                DEFAULT_NAME,
                                MethodTypeDesc.of(CD_String, CD_int),
                                "Hello \u0001"
                        ),
                        Intrinsics.ldc(1)
                );
                """);

        assertThat(testCase.compilation()).succeeded();
        assertEquals("Hello 1", testCase.call());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "invokeDynamic");
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertTrue(CompileTestHelper.hasInvokeDynamic(methodCode), "expected invokedynamic instruction to be emitted");
        assertFalse(CompileTestHelper.hasCheckcast(methodCode, CD_Object.arrayType()), "fixed-arity Object[] bridge checkcast should have been removed");
    }

    @Test
    void supportsNestedIntrinsicsInsideInvokeDynamicBootstrapArguments() throws Exception {
        var testCase = CompileTestHelper.compile("""
                return Intrinsics.invokeDynamic(
                        DynamicCallSiteDesc.of(
                                ConstantDescs.ofCallsiteBootstrap(
                                        StringConcatFactory.class.describeConstable().orElseThrow(),
                                        "makeConcatWithConstants",
                                        CD_CallSite,
                                        CD_String,
                                        CD_Object.arrayType()
                                ),
                                DEFAULT_NAME,
                                MethodTypeDesc.of(CD_String),
                                Intrinsics.ldc("Hello world")
                        )
                );
                """);

        assertThat(testCase.compilation()).succeeded();
        assertEquals("Hello world", testCase.call());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "invokeDynamic");
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertTrue(CompileTestHelper.hasInvokeDynamic(methodCode), "expected invokedynamic instruction to be emitted");
    }

    @Test
    void supportsInvokeDynamicWithoutDynamicArguments() throws Exception {
        var testCase = CompileTestHelper.compile("""
                return Intrinsics.invokeDynamic(
                        DynamicCallSiteDesc.of(
                                ConstantDescs.ofCallsiteBootstrap(
                                        StringConcatFactory.class.describeConstable().orElseThrow(),
                                        "makeConcatWithConstants",
                                        CD_CallSite,
                                        CD_String,
                                        CD_Object.arrayType()
                                ),
                                DEFAULT_NAME,
                                MethodTypeDesc.of(CD_String),
                                "Hello world"
                        )
                );
                """);

        assertThat(testCase.compilation()).succeeded();
        assertEquals("Hello world", testCase.call());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "invokeDynamic");
        assertTrue(CompileTestHelper.hasInvokeDynamic(methodCode), "expected invokedynamic instruction to be emitted");
    }

    @Test
    void supportsMultipleNestedIntrinsicsInsideInvokeDynamicBuilders() throws Exception {
        var testCase = CompileTestHelper.compile("""
                return Intrinsics.invokeDynamic(
                        DynamicCallSiteDesc.of(
                                ConstantDescs.ofCallsiteBootstrap(
                                        StringConcatFactory.class.describeConstable().orElseThrow(),
                                        "makeConcatWithConstants",
                                        CD_CallSite,
                                        CD_String,
                                        CD_Object.arrayType()
                                ),
                                DEFAULT_NAME,
                                MethodTypeDesc.of(CD_String, CD_Object, CD_Object),
                                "\u0001 \u0001"
                        ),
                        Intrinsics.ldc("Hello"),
                        Intrinsics.ldc(CD_Integer)
                );
                """);

        assertThat(testCase.compilation()).succeeded();
        assertEquals("Hello " + Integer.class, testCase.call());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "invokeDynamic");
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertTrue(CompileTestHelper.hasInvokeDynamic(methodCode), "expected invokedynamic instruction to be emitted");
    }

    @Test
    void supportsMixedPrimitiveAndReferenceNestedIntrinsicsInsideInvokeDynamicBuilders() throws Exception {
        var testCase = CompileTestHelper.compile("""
                return Intrinsics.invokeDynamic(
                        DynamicCallSiteDesc.of(
                                ConstantDescs.ofCallsiteBootstrap(
                                        StringConcatFactory.class.describeConstable().orElseThrow(),
                                        "makeConcatWithConstants",
                                        CD_CallSite,
                                        CD_String,
                                        CD_Object.arrayType()
                                ),
                                DEFAULT_NAME,
                                MethodTypeDesc.of(CD_String, CD_int, CD_Class),
                                "\u0001 \u0001"
                        ),
                        Intrinsics.ldc(1),
                        Intrinsics.ldc(CD_Integer)
                );
                """);

        assertThat(testCase.compilation()).succeeded();
        assertEquals("1 " + Integer.class, testCase.call());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "invokeDynamic");
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertTrue(CompileTestHelper.hasInvokeDynamic(methodCode), "expected invokedynamic instruction to be emitted");
    }

    @Test
    void supportsExplicitlyCastNestedNullArrayLdcInsideInvokeDynamicBuilders() throws Exception {
        var testCase = CompileTestHelper.compile(
                CompileTestHelper.javaSource("IndyHelpers", INDY_HELPERS_SOURCE),
                CompileTestHelper.sampleSource("""
                        var indyHelpers = ClassDesc.of("IndyHelpers");
                        var bootstrap = ConstantDescs.ofCallsiteBootstrap(indyHelpers, "bootstrap", CD_CallSite, CD_MethodHandle);
                        var returnArray = MethodHandleDesc.ofMethod(
                                DirectMethodHandleDesc.Kind.STATIC,
                                indyHelpers,
                                "returnArray",
                                MethodTypeDesc.of(CD_Object.arrayType(), CD_Object.arrayType())
                        );
                        return Intrinsics.invokeDynamic(
                                DynamicCallSiteDesc.of(
                                        bootstrap,
                                        DEFAULT_NAME,
                                        MethodTypeDesc.of(CD_Object.arrayType(), CD_Object.arrayType()),
                                        returnArray
                                ),
                                (Object[]) Intrinsics.ldc(DynamicConstantDesc.ofCanonical(
                                        BSM_NULL_CONSTANT,
                                        DEFAULT_NAME,
                                        CD_Object.arrayType(),
                                        new ConstantDesc[0]
                                ))
                        );
                        """)
        );

        assertThat(testCase.compilation()).succeeded();
        assertNull(testCase.call());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "invokeDynamic");
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertTrue(CompileTestHelper.hasInvokeDynamic(methodCode), "expected invokedynamic instruction to be emitted");
    }

    @Test
    void supportsExplicitlyCastNarrowedReferenceLdcInsideInvokeDynamicBuilders() throws Exception {
        var testCase = CompileTestHelper.compile(
                CompileTestHelper.javaSource("IndyHelpers", INDY_HELPERS_SOURCE),
                CompileTestHelper.javaSource("Foo", "public class Foo {}"),
                CompileTestHelper.javaSource("Bar", "public final class Bar extends Foo {}"),
                CompileTestHelper.sampleSource("""
                        var fooClass = ClassDesc.of("Foo");
                        var barClass = ClassDesc.of("Bar");
                        var indyHelpers = ClassDesc.of("IndyHelpers");
                        var bootstrap = ConstantDescs.ofCallsiteBootstrap(indyHelpers, "bootstrap", CD_CallSite, CD_MethodHandle);
                        var returnObject = MethodHandleDesc.ofMethod(
                                DirectMethodHandleDesc.Kind.STATIC,
                                indyHelpers,
                                "returnObject",
                                MethodTypeDesc.of(CD_Object, CD_Object)
                        );
                        var barCtor = MethodHandleDesc.ofConstructor(barClass);
                        return Intrinsics.invokeDynamic(
                                DynamicCallSiteDesc.of(
                                        bootstrap,
                                        DEFAULT_NAME,
                                        MethodTypeDesc.of(CD_Object, barClass),
                                        returnObject
                                ),
                                (Bar) Intrinsics.ldc(DynamicConstantDesc.ofNamed(
                                        BSM_INVOKE,
                                        "bar",
                                        fooClass,
                                        barCtor
                                ))
                        );
                        """)
        );

        assertThat(testCase.compilation()).succeeded();
        var result = testCase.call();
        assertNotNull(result);
        assertEquals("Bar", result.getClass().getSimpleName());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "invokeDynamic");
        assertNoMethodCall(methodCode, CD_Intrinsics, "ldc");
        assertTrue(CompileTestHelper.hasInvokeDynamic(methodCode), "expected invokedynamic instruction to be emitted");
    }

    @Test
    void rejectsExplicitlyCastNestedReferenceLdcThatDoesNotMatchSingleObjectArrayInvokeDynamicParameter() {
        var testCase = CompileTestHelper.compile(
                CompileTestHelper.javaSource("IndyHelpers", INDY_HELPERS_SOURCE),
                CompileTestHelper.sampleSource("""
                        var indyHelpers = ClassDesc.of("IndyHelpers");
                        var bootstrap = ConstantDescs.ofCallsiteBootstrap(indyHelpers, "bootstrap", CD_CallSite, CD_MethodHandle);
                        var returnObject = MethodHandleDesc.ofMethod(
                                DirectMethodHandleDesc.Kind.STATIC,
                                indyHelpers,
                                "returnObject",
                                MethodTypeDesc.of(CD_Object, CD_Object)
                        );
                        return Intrinsics.invokeDynamic(
                                DynamicCallSiteDesc.of(
                                        bootstrap,
                                        DEFAULT_NAME,
                                        MethodTypeDesc.of(CD_Object, CD_Object.arrayType()),
                                        returnObject
                                ),
                                (Object[]) Intrinsics.ldc(CD_Integer)
                        );
                        """)
        );

        assertThat(testCase.compilation()).failed();
        assertThat(testCase.compilation()).hadErrorContaining("Dynamic argument 1 to Intrinsics.invokeDynamic(...) resolves to Ljava/lang/Class; but invocation type expects [Ljava/lang/Object;");
    }

    @Test
    void rejectsNestedNullLdcThatDoesNotMatchPrimitiveInvokeDynamicParameter() {
        var testCase = CompileTestHelper.compile("""
                return Intrinsics.invokeDynamic(
                        DynamicCallSiteDesc.of(
                                ConstantDescs.ofCallsiteBootstrap(
                                        StringConcatFactory.class.describeConstable().orElseThrow(),
                                        "makeConcatWithConstants",
                                        CD_CallSite,
                                        CD_String,
                                        CD_Object.arrayType()
                                ),
                                DEFAULT_NAME,
                                MethodTypeDesc.of(CD_String, CD_int),
                                "Hello \u0001"
                        ),
                        Intrinsics.ldc(DynamicConstantDesc.ofCanonical(
                                BSM_NULL_CONSTANT,
                                DEFAULT_NAME,
                                CD_Integer,
                                new ConstantDesc[0]
                        ))
                );
                """);

        assertThat(testCase.compilation()).failed();
        assertThat(testCase.compilation()).hadErrorContaining("Dynamic argument 1 to Intrinsics.invokeDynamic(...) resolves to Ljava/lang/Object; but invocation type expects I");
    }

    @Test
    void rejectsNestedReferenceLdcThatDoesNotMatchSingleObjectArrayInvokeDynamicParameter() {
        var testCase = CompileTestHelper.compile("""
                return Intrinsics.invokeDynamic(
                        DynamicCallSiteDesc.of(
                                ConstantDescs.ofCallsiteBootstrap(
                                        StringConcatFactory.class.describeConstable().orElseThrow(),
                                        "makeConcatWithConstants",
                                        CD_CallSite,
                                        CD_Object,
                                        CD_Object.arrayType()
                                ),
                                DEFAULT_NAME,
                                MethodTypeDesc.of(CD_Object, CD_Object.arrayType()),
                                "\u0001"
                        ),
                        Intrinsics.ldc(CD_Integer)
                );
                """);

        assertThat(testCase.compilation()).failed();
        assertThat(testCase.compilation()).hadErrorContaining("Dynamic argument 1 to Intrinsics.invokeDynamic(...) resolves to Ljava/lang/Class; but invocation type expects [Ljava/lang/Object;");
    }

    @Test
    void rejectsNestedPrimitiveLdcThatDoesNotMatchSingleObjectArrayInvokeDynamicParameter() {
        var testCase = CompileTestHelper.compile("""
                return Intrinsics.invokeDynamic(
                        DynamicCallSiteDesc.of(
                                ConstantDescs.ofCallsiteBootstrap(
                                        StringConcatFactory.class.describeConstable().orElseThrow(),
                                        "makeConcatWithConstants",
                                        CD_CallSite,
                                        CD_Object,
                                        CD_Object.arrayType()
                                ),
                                DEFAULT_NAME,
                                MethodTypeDesc.of(CD_Object, CD_Object.arrayType()),
                                "\u0001"
                        ),
                        Intrinsics.ldc(1)
                );
                """);

        assertThat(testCase.compilation()).failed();
        assertThat(testCase.compilation()).hadErrorContaining("Dynamic argument 1 to Intrinsics.invokeDynamic(...) resolves to Ljava/lang/Integer; but invocation type expects [Ljava/lang/Object;");
    }

    @Test
    void rejectsNestedReferenceLdcThatDoesNotMatchPrimitiveInvokeDynamicParameter() {
        var testCase = CompileTestHelper.compile("""
                return Intrinsics.invokeDynamic(
                        DynamicCallSiteDesc.of(
                                ConstantDescs.ofCallsiteBootstrap(
                                        StringConcatFactory.class.describeConstable().orElseThrow(),
                                        "makeConcatWithConstants",
                                        CD_CallSite,
                                        CD_String,
                                        CD_Object.arrayType()
                                ),
                                DEFAULT_NAME,
                                MethodTypeDesc.of(CD_String, CD_int),
                                "Hello \u0001"
                        ),
                        Intrinsics.ldc(CD_Integer)
                );
                """);

        assertThat(testCase.compilation()).failed();
        assertThat(testCase.compilation()).hadErrorContaining("Dynamic argument 1 to Intrinsics.invokeDynamic(...) resolves to Ljava/lang/Class; but invocation type expects I");
    }

    @Test
    void rewritesInvokeDynamicAndRemovesRedundantCheckcast() throws Exception {
        var testCase = CompileTestHelper.compile("""
                int one = 1;
                return Intrinsics.invokeDynamic(
                        DynamicCallSiteDesc.of(
                                ConstantDescs.ofCallsiteBootstrap(
                                        StringConcatFactory.class.describeConstable().orElseThrow(),
                                        "makeConcatWithConstants",
                                        CD_CallSite,
                                        CD_String,
                                        CD_Object.arrayType()
                                ),
                                DEFAULT_NAME,
                                MethodTypeDesc.of(CD_String, CD_int),
                                "Hello \u0001"
                        ),
                        one
                );
                """);

        assertThat(testCase.compilation()).succeeded();
        assertEquals("Hello 1", testCase.call());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "invokeDynamic");
        assertTrue(methodCode.iterator().hasNext());
        assertTrue(CompileTestHelper.hasInvokeDynamic(methodCode), "expected invokedynamic instruction to be emitted");
        assertFalse(CompileTestHelper.hasStringCheckcast(methodCode), "redundant String checkcast should have been removed");
    }

    @Test
    void allowsNonConstantDynamicArguments() throws Exception {
        var testCase = CompileTestHelper.compile("""
                var number = 1;
                number = 2;
                return Intrinsics.invokeDynamic(
                        DynamicCallSiteDesc.of(
                                ConstantDescs.ofCallsiteBootstrap(
                                        StringConcatFactory.class.describeConstable().orElseThrow(),
                                        "makeConcatWithConstants",
                                        CD_CallSite,
                                        CD_String,
                                        CD_Object.arrayType()
                                ),
                                DEFAULT_NAME,
                                MethodTypeDesc.of(CD_String, CD_int),
                                "Hello \u0001"
                        ),
                        number
                );
                """);

        assertThat(testCase.compilation()).succeeded();
        assertEquals("Hello 2", testCase.call());

        var methodCode = testCase.methodCode();
        assertNoMethodCall(methodCode, CD_Intrinsics, "invokeDynamic");
        assertTrue(CompileTestHelper.hasInvokeDynamic(methodCode), "expected invokedynamic instruction to be emitted");
    }

    @Test
    void rejectsInvokeDynamicWithUnexpectedExtraDynamicArgument() {
        var testCase = CompileTestHelper.compile("""
                int one = 1;
                return Intrinsics.invokeDynamic(
                        DynamicCallSiteDesc.of(
                                ConstantDescs.ofCallsiteBootstrap(
                                        StringConcatFactory.class.describeConstable().orElseThrow(),
                                        "makeConcatWithConstants",
                                        CD_CallSite,
                                        CD_String,
                                        CD_Object.arrayType()
                                ),
                                DEFAULT_NAME,
                                MethodTypeDesc.of(CD_String, CD_int),
                                "Hello \u0001"
                        ),
                        one,
                        2
                );
                """);

        assertThat(testCase.compilation()).failed();
        assertThat(testCase.compilation()).hadErrorContaining("dynamic argument count must match DynamicCallSiteDesc invocation type");
    }
}
