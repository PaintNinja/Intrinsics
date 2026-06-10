package ga.ozli.intrinsics.compilerplugin;

import com.google.testing.compile.Compilation;
import com.google.testing.compile.Compiler;
import com.google.testing.compile.JavaFileObjects;
import ga.ozli.intrinsics.api.Intrinsics;
import org.intellij.lang.annotations.Language;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import module java.base;

import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;

import static org.junit.jupiter.api.Assertions.assertFalse;

@NullMarked
final class CompileTestHelper {
    private CompileTestHelper() {}

    static final ClassDesc CD_Intrinsics = Intrinsics.class.describeConstable().orElseThrow();
    static final ClassDesc CD_Optional = Optional.class.describeConstable().orElseThrow();

    @Language("Java")
    static final String SOURCE_PREFIX = """
            import ga.ozli.intrinsics.api.Intrinsics;

            import java.lang.constant.*;
            import java.lang.invoke.StringConcatFactory;
            import java.util.concurrent.Callable;
            import org.jspecify.annotations.*;
            
            import static java.lang.constant.ConstantDescs.*;
            
            @NullMarked
            public final class TestCase implements Callable<@Nullable Object> {
                @Override
                public @Nullable Object call() {
            """;

    static JavaFileObject sampleSource(@Language(value = "Java", prefix = SOURCE_PREFIX, suffix = "\n    }\n}\n") String sourceBody) {
        return javaSource("TestCase", SOURCE_PREFIX + sourceBody + """
                    }
                }
                """);
    }

    static JavaFileObject javaSource(String binaryName, @Language("Java") String sourceCode) {
        return JavaFileObjects.forSourceString(binaryName, sourceCode);
    }

    static CompilationResult compile(@Language(value = "Java", prefix = SOURCE_PREFIX, suffix = "\n    }\n}\n") String sourceBody) {
        return compile(sampleSource(sourceBody));
    }

    static CompilationResult compile(JavaFileObject... sources) {
        var currentClassPath = Arrays.stream(System.getProperty("java.class.path", "").split(Pattern.quote(File.pathSeparator)))
                .filter(entry -> !entry.isBlank())
                .map(File::new)
                .toList();

        Compilation compilation = Compiler.javac()
                .withClasspath(currentClassPath)
                .withOptions("-g", "-Xplugin:dev.lukebemish.javac-post-processor intrinsics")
                .compile(sources);

        return new CompilationResult(compilation);
    }

    static void assertNoMethodCall(CodeModel methodCode, ClassDesc owner, String methodName) {
        List<String> seen = new ArrayList<>();
        for (var element : methodCode) {
            if (element instanceof InvokeInstruction invokeInstruction) {
                seen.add(invokeInstruction.owner().asInternalName() + '#' + invokeInstruction.name().stringValue() + invokeInstruction.type().stringValue());
                assertFalse(invokeInstruction.owner().matches(owner) && invokeInstruction.name().equalsString(methodName), () ->
                        "unexpected method call " + owner + '#' + methodName + " in " + seen  + ". Bytecode: " + methodCode.elementList());
            }
        }
    }

    static boolean hasInvokeDynamic(CodeModel methodCode) {
        return methodCode.elementStream().anyMatch(element -> element instanceof InvokeDynamicInstruction);
    }

    static boolean hasConstantDynamic(CodeModel methodCode) {
        return methodCode.elementStream()
                .filter(ConstantInstruction.LoadConstantInstruction.class::isInstance)
                .map(ConstantInstruction.LoadConstantInstruction.class::cast)
                .anyMatch(instruction -> instruction.constantValue() instanceof DynamicConstantDesc<?>);
    }

    static boolean hasExplicitCastConstantDynamic(CodeModel methodCode, ClassDesc targetType) {
        return methodCode.elementStream()
                .filter(ConstantInstruction.LoadConstantInstruction.class::isInstance)
                .map(ConstantInstruction.LoadConstantInstruction.class::cast)
                .map(ConstantInstruction.LoadConstantInstruction::constantValue)
                .filter(DynamicConstantDesc.class::isInstance)
                .map(DynamicConstantDesc.class::cast)
                .anyMatch(dynamicConstantDesc -> dynamicConstantDesc.bootstrapMethod().equals(ConstantDescs.BSM_EXPLICIT_CAST)
                        && dynamicConstantDesc.constantType().equals(targetType));
    }

    static boolean hasCheckcast(CodeModel methodCode, ClassDesc targetType) {
        return methodCode.elementStream()
                .filter(TypeCheckInstruction.class::isInstance)
                .map(TypeCheckInstruction.class::cast)
                .anyMatch(typeCheckInstruction -> typeCheckInstruction.opcode() == Opcode.CHECKCAST
                        && typeCheckInstruction.type().asSymbol().equals(targetType));
    }

    static boolean hasStringCheckcast(CodeModel methodCode) {
        return hasCheckcast(methodCode, ConstantDescs.CD_String);
    }

    record CompilationResult(Compilation compilation) {
        private static final MethodTypeDesc RETURNS_OBJECT = MethodTypeDesc.of(ConstantDescs.CD_Object);

        CodeModel methodCode() throws IOException {
            var bytes = readClassBytes("TestCase");
            return ClassFile.of().parse(bytes).methods().stream()
                    .filter(method -> method.methodName().equalsString("call"))
                    .filter(method -> method.methodType().isMethodType(RETURNS_OBJECT))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Method not found: TestCase#call()Ljava/lang/Object;"))
                    .code()
                    .orElseThrow(() -> new IllegalArgumentException("Method TestCase#call() has no code"));
        }

        private String diagnosticsText() {
            return compilation.diagnostics().stream()
                    .map(Object::toString)
                    .reduce((left, right) -> left + System.lineSeparator() + right)
                    .orElse("");
        }

        private byte[] readClassBytes(String binaryName) throws IOException {
            int packageSeparator = binaryName.lastIndexOf('.');
            String packageName = packageSeparator < 0 ? "" : binaryName.substring(0, packageSeparator);
            String relativeName = (packageSeparator < 0 ? binaryName : binaryName.substring(packageSeparator + 1)) + ".class";
            String expectedSuffix = binaryName.replace('.', '/') + ".class";

            var classFile = compilation.generatedFile(StandardLocation.CLASS_OUTPUT, packageName, relativeName)
                    .or(() -> compilation.generatedFiles().stream()
                            .filter(file -> file.getKind() == JavaFileObject.Kind.CLASS)
                            .filter(file -> {
                                String path = file.toUri().getPath();
                                return path != null && (path.endsWith('/' + expectedSuffix) || path.endsWith(expectedSuffix));
                            })
                            .findFirst())
                    .orElseThrow(() -> new IllegalArgumentException("Class not found: " + binaryName + System.lineSeparator() + diagnosticsText()));

            try (var inputStream = classFile.openInputStream()) {
                return inputStream.readAllBytes();
            }
        }

        @Nullable Object call() throws Exception {
            ClassLoader loader = new ClassLoader(CompileTestHelper.class.getClassLoader()) {
                @Override
                protected Class<?> findClass(String name) throws ClassNotFoundException {
                    try {
                        byte[] bytes = readClassBytes(name);
                        return defineClass(name, bytes, 0, bytes.length);
                    } catch (IOException | RuntimeException exception) {
                        throw new ClassNotFoundException(name, exception);
                    }
                }
            };

            var testCase = (Callable<? extends @Nullable Object>) loader.loadClass("TestCase").getDeclaredConstructor().newInstance();
            return testCase.call();
        }
    }
}
