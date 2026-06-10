package ga.ozli.intrinsics.compilerplugin;

import com.sun.source.util.JavacTask;
import com.sun.source.util.TaskEvent;
import com.sun.source.util.TaskListener;
import com.sun.source.util.Trees;
import dev.lukebemish.javacpostprocessor.PostProcessor;
import ga.ozli.intrinsics.api.Intrinsics;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import javax.lang.model.element.ExecutableElement;
import javax.lang.model.type.TypeMirror;
import javax.tools.JavaFileManager;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/// Entry point for the `intrinsics` post-processor.
///
/// ## Pipeline
/// 1. During javac analysis, collect one `LdcPlan` per `Intrinsics.ldc(...)` call.
/// 2. During ASM rewriting, apply those plans to the matching bytecode methods.
public final class IntrinsicsCompilerPlugin implements PostProcessor {
    private final HashMap<String, Map<MethodKey, List<LdcPlan>>> targets = new HashMap<>();

    /// Identifies a method by JVM name and descriptor.
    ///
    /// This matches how ASM exposes methods during bytecode rewriting.
    private record MethodKey(String name, String descriptor) {}

    @Override
    public void init(JavacTask task) {
        targets.clear();
        Trees trees = Trees.instance(task);
        task.addTaskListener(new TaskListener() {
            private @Nullable TypeMirror intrinsicsClass;

            @Override
            public void finished(TaskEvent event) {
                if (event.getKind() != TaskEvent.Kind.ANALYZE)
                    return;

                if (intrinsicsClass == null)
                    intrinsicsClass = task.getElements().getTypeElement(Intrinsics.class.getCanonicalName()).asType();

                assert intrinsicsClass != null;
                var typeElement = event.getTypeElement();
                String owner = DescriptorUtils.binaryName(typeElement, task);
                for (var enclosedElement : typeElement.getEnclosedElements()) {
                    if (!(enclosedElement instanceof ExecutableElement method))
                        continue;

                    List<LdcPlan> plans = LdcExpressionResolver.collectPlansForMethod(task, trees, method, intrinsicsClass);
                    if (!plans.isEmpty())
                        targets.computeIfAbsent(owner, ignored -> new HashMap<>())
                                .put(new MethodKey(method.getSimpleName().toString(), DescriptorUtils.descriptor(method.asType(), task)), plans);
                }
            }
        });
    }

    @Override
    public String name() {
        return "intrinsics";
    }

    @Override
    public ClassVisitor visit(ClassVisitor next, String binaryName, JavaFileManager fileManager, JavaFileManager.Location location) {
        var methods = targets.get(binaryName);
        if (methods == null || methods.isEmpty())
            return next;

        return new ClassVisitor(Opcodes.ASM9, next) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                var methodVisitor = super.visitMethod(access, name, descriptor, signature, exceptions);
                var plans = methods.get(new MethodKey(name, descriptor));
                if (plans == null || plans.isEmpty())
                    return methodVisitor;

                return IntrinsicsBytecodeRewriter.rewritingVisitor(methodVisitor, binaryName.replace('.', '/'), access, name, descriptor, signature, exceptions, plans);
            }
        };
    }
}
