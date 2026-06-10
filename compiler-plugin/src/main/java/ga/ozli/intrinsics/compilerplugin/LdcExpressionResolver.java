package ga.ozli.intrinsics.compilerplugin;

import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import org.jspecify.annotations.Nullable;

import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Element;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;
import javax.tools.Diagnostic;
import java.lang.constant.*;
import java.lang.invoke.MethodType;
import java.lang.reflect.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

/// Resolves source expressions inside `Intrinsics.ldc(...)` into final `ConstantDesc`s.
///
/// This pass statically evaluates descriptor-building expressions, requiring their
/// inputs to be constants or effectively final locals.
final class LdcExpressionResolver {
    static final class CompileError extends RuntimeException {
        CompileError(String message) {
            super(message);
        }
    }

    private LdcExpressionResolver() {}

    static List<LdcPlan> collectPlansForMethod(JavacTask task, Trees trees, ExecutableElement method, TypeMirror intrinsicsClass) {
        var methodPath = trees.getPath(method);
        if (methodPath == null)
            return List.of();
        return new MethodPlanCollector(task, trees, intrinsicsClass).collect(methodPath);
    }

    static boolean isIntrinsicsLdc(ExecutableElement method, TypeMirror intrinsicsClass, JavacTask task) {
        return method.getSimpleName().contentEquals("ldc")
                && task.getTypes().isSameType(enclosingType(method).asType(), intrinsicsClass);
    }

    static boolean isIntrinsicsInvokeDynamic(ExecutableElement method, TypeMirror intrinsicsClass, JavacTask task) {
        return method.getSimpleName().contentEquals("invokeDynamic")
                && task.getTypes().isSameType(enclosingType(method).asType(), intrinsicsClass);
    }

    private static @Nullable LdcPlan resolveCall(MethodInvocationTree invocation, TreePath invocationPath, Trees trees, JavacTask task, Map<VariableElement, ResolvedValue> localValues) {
        var target = trees.getElement(new TreePath(invocationPath, invocation.getMethodSelect()));
        if (!(target instanceof ExecutableElement executableElement))
            return null;
        var intrinsicsClass = enclosingType(executableElement).asType();
        if (isIntrinsicsInvokeDynamic(executableElement, intrinsicsClass, task))
            return resolveInvokeDynamicCall(invocation, invocationPath, trees, task, localValues);

        if (invocation.getArguments().size() != 1)
            return null;

        var argumentPath = new TreePath(invocationPath, invocation.getArguments().getFirst());
        var resolved = evaluateConstantExpression(
                invocation.getArguments().getFirst(),
                argumentPath,
                trees,
                task,
                localValues,
                "Argument to Intrinsics.ldc(...) must be constant or effectively final"
        );
        if (shouldPassThroughIntrinsic(invocationPath, trees, task))
            return new LdcPlan.PassThroughArgument();
        return new LdcPlan.EmitConstant(
                toEmittedConstant(resolved.value()),
                isPrimitiveRequest(invocationPath, trees),
                LdcPlan.PrimitiveAdapter.forResolvedValue(resolved.value())
        );
    }

    private static @Nullable LdcPlan resolveInvokeDynamicCall(MethodInvocationTree invocation, TreePath invocationPath, Trees trees, JavacTask task, Map<VariableElement, ResolvedValue> localValues) {
        if (invocation.getArguments().isEmpty())
            return null;

        var bootstrapArgument = invocation.getArguments().getFirst();
        var resolvedBootstrap = evaluateConstantExpression(
                bootstrapArgument,
                new TreePath(invocationPath, bootstrapArgument),
                trees,
                task,
                localValues,
                "First argument to Intrinsics.invokeDynamic(...) must be constant or effectively final"
        ).value();
        if (!(resolvedBootstrap instanceof DynamicCallSiteDesc dynamicCallSiteDesc))
            throw new CompileError("First argument to Intrinsics.invokeDynamic(...) must evaluate to DynamicCallSiteDesc");

        int providedArgs = invocation.getArguments().size() - 1;
        int invocationParameters = dynamicCallSiteDesc.invocationType().parameterCount();
        if (providedArgs != invocationParameters)
            throw new CompileError("Intrinsics.invokeDynamic(...) dynamic argument count must match DynamicCallSiteDesc invocation type");
        if (!(dynamicCallSiteDesc.bootstrapMethod() instanceof DirectMethodHandleDesc))
            throw new CompileError("DynamicCallSiteDesc bootstrap method must be a DirectMethodHandleDesc");

        return new LdcPlan.InvokeDynamic(
                dynamicCallSiteDesc,
                collectInvokeDynamicArguments(invocation, invocationPath, trees, task, localValues, dynamicCallSiteDesc)
        );
    }

    private static List<LdcPlan.InvokeDynamicArgument> collectInvokeDynamicArguments(
            MethodInvocationTree invocation,
            TreePath invocationPath,
            Trees trees,
            JavacTask task,
            Map<VariableElement, ResolvedValue> localValues,
            DynamicCallSiteDesc dynamicCallSiteDesc
    ) {
        var dynamicArguments = new ArrayList<LdcPlan.InvokeDynamicArgument>();
        for (int argumentIndex = 1; argumentIndex < invocation.getArguments().size(); argumentIndex++) {
            var argument = invocation.getArguments().get(argumentIndex);
            dynamicArguments.add(resolveInvokeDynamicArgument(
                    argument,
                    new TreePath(invocationPath, argument),
                    trees,
                    task,
                    localValues,
                    dynamicCallSiteDesc.invocationType().parameterType(argumentIndex - 1),
                    argumentIndex
            ));
        }
        return List.copyOf(dynamicArguments);
    }

    private static LdcPlan.InvokeDynamicArgument resolveInvokeDynamicArgument(
            ExpressionTree argument,
            TreePath argumentPath,
            Trees trees,
            JavacTask task,
            Map<VariableElement, ResolvedValue> localValues,
            ClassDesc expectedType,
            int argumentIndex
    ) {
        var unwrapped = unwrapInvokeDynamicArgument(argument, argumentPath, trees);
        if (unwrapped.expression() instanceof MethodInvocationTree nestedInvocation) {
            var target = trees.getElement(new TreePath(unwrapped.path(), nestedInvocation.getMethodSelect()));
            if (target instanceof ExecutableElement executableElement
                    && isIntrinsicsLdc(executableElement, enclosingType(executableElement).asType(), task)) {
                var nestedPlan = resolveCall(nestedInvocation, unwrapped.path(), trees, task, localValues);
                if (nestedPlan instanceof LdcPlan.EmitConstant emitConstant) {
                    var argumentState = invokeDynamicArgumentState(emitConstant, unwrapped.castTypes(), task);
                    if (argumentState == null || !isInvokeDynamicArgumentCompatible(argumentState, expectedType, task)) {
                        throw new CompileError("Dynamic argument " + argumentIndex + " to Intrinsics.invokeDynamic(...) resolves to "
                                + describeInvokeDynamicArgumentClassDesc(emitConstant).descriptorString()
                                + " but invocation type expects "
                                + expectedType.descriptorString());
                    }
                    return new LdcPlan.InvokeDynamicArgument.InlineConstant(emitConstant);
                }
            }
        }
        return new LdcPlan.InvokeDynamicArgument.Runtime();
    }

    private static @Nullable InvokeDynamicArgumentState invokeDynamicArgumentState(LdcPlan.EmitConstant emitConstant, List<TypeMirror> castTypes, JavacTask task) {
        var state = new InvokeDynamicArgumentState(
                DescriptorUtils.typeMirror(describeInvokeDynamicArgumentClassDesc(emitConstant), task),
                emitConstant.primitiveAdapter()
        );
        for (int castIndex = castTypes.size() - 1; castIndex >= 0; castIndex--) {
            state = applyInvokeDynamicArgumentCast(state, castTypes.get(castIndex), task);
            if (state == null)
                return null;
        }
        return state;
    }

    private static @Nullable InvokeDynamicArgumentState applyInvokeDynamicArgumentCast(InvokeDynamicArgumentState state, TypeMirror castType, JavacTask task) {
        var erasedCastType = task.getTypes().erasure(castType);
        if (erasedCastType.getKind().isPrimitive()) {
            var primitiveAdapter = state.primitiveAdapter();
            var castClassDesc = DescriptorUtils.classDesc(erasedCastType, task);
            if (primitiveAdapter == null || !primitiveAdapter.primitiveClassDesc().equals(castClassDesc))
                return null;
            return new InvokeDynamicArgumentState(erasedCastType, primitiveAdapter);
        }

        if (!isReferenceCastCompatible(state.type(), erasedCastType, task))
            return null;
        return new InvokeDynamicArgumentState(erasedCastType, null);
    }

    private static boolean isReferenceCastCompatible(TypeMirror sourceType, TypeMirror targetType, JavacTask task) {
        var types = task.getTypes();
        return types.isAssignable(types.erasure(sourceType), types.erasure(targetType))
                || types.isAssignable(types.erasure(targetType), types.erasure(sourceType));
    }

    private static boolean isInvokeDynamicArgumentCompatible(InvokeDynamicArgumentState argumentState, ClassDesc expectedType, JavacTask task) {
        if (expectedType.isPrimitive()) {
            if (argumentState.type().getKind().isPrimitive())
                return DescriptorUtils.classDesc(argumentState.type(), task).equals(expectedType);

            var primitiveAdapter = argumentState.primitiveAdapter();
            return primitiveAdapter != null && primitiveAdapter.primitiveClassDesc().equals(expectedType);
        }

        if (argumentState.type().getKind().isPrimitive())
            return false;
        return task.getTypes().isAssignable(
                task.getTypes().erasure(argumentState.type()),
                DescriptorUtils.typeMirror(expectedType, task)
        );
    }

    private static ClassDesc describeInvokeDynamicArgumentClassDesc(LdcPlan.EmitConstant emitConstant) {
        var primitiveAdapter = emitConstant.primitiveAdapter();
        if (primitiveAdapter != null)
            return primitiveAdapter.wrapperClassDesc();
        return AsmConstantUtils.constantType(emitConstant.constantForBytecode());
    }

    private static UnwrappedInvokeDynamicArgument unwrapInvokeDynamicArgument(ExpressionTree expression, TreePath expressionPath, Trees trees) {
        var currentExpression = expression;
        var currentPath = expressionPath;
        var castTypes = new ArrayList<TypeMirror>();
        while (true) {
            if (currentExpression instanceof ParenthesizedTree parenthesizedTree) {
                currentExpression = parenthesizedTree.getExpression();
                currentPath = new TreePath(currentPath, currentExpression);
                continue;
            }
            if (currentExpression instanceof TypeCastTree typeCastTree) {
                var castType = trees.getTypeMirror(currentPath);
                if (castType != null)
                    castTypes.add(castType);
                currentExpression = typeCastTree.getExpression();
                currentPath = new TreePath(currentPath, currentExpression);
                continue;
            }
            break;
        }
        return new UnwrappedInvokeDynamicArgument(currentExpression, currentPath, castTypes);
    }

    private record UnwrappedInvokeDynamicArgument(ExpressionTree expression, TreePath path, List<TypeMirror> castTypes) {}

    private record InvokeDynamicArgumentState(TypeMirror type, LdcPlan.@Nullable PrimitiveAdapter primitiveAdapter) {}

    private static boolean shouldPassThroughIntrinsic(TreePath invocationPath, Trees trees, JavacTask task) {
        var parentPath = invocationPath.getParentPath();
        if (parentPath == null)
            return false;

        var constantDescType = task.getElements().getTypeElement("java.lang.constant.ConstantDesc").asType();
        return switch (parentPath.getLeaf()) {
            case VariableTree variableTree when variableTree.getInitializer() == invocationPath.getLeaf() ->
                    hasExplicitConstantDescTarget(new TreePath(parentPath, variableTree.getType()), trees, task, constantDescType);
            case MethodInvocationTree methodInvocationTree -> isConstantDescParameter(
                    methodInvocationTree.getArguments(),
                    invocationPath.getLeaf(),
                    trees.getElement(parentPath),
                    task,
                    constantDescType
            );
            case NewClassTree newClassTree -> isConstantDescParameter(
                    newClassTree.getArguments(),
                    invocationPath.getLeaf(),
                    trees.getElement(parentPath),
                    task,
                    constantDescType
            );
            default -> false;
        };
    }

    private static boolean hasExplicitConstantDescTarget(TreePath typePath, Trees trees, JavacTask task, TypeMirror constantDescType) {
        var typeLeaf = typePath.getLeaf();
        if (typeLeaf == null || typeLeaf.toString().equals("var"))
            return false;
        return isConstantDescType(trees.getTypeMirror(typePath), task, constantDescType);
    }

    private static boolean isConstantDescParameter(List<? extends ExpressionTree> arguments, Tree expression, Object invokedElement, JavacTask task, TypeMirror constantDescType) {
        if (!(invokedElement instanceof ExecutableElement executableElement))
            return false;
        int argumentIndex = -1;
        for (int index = 0; index < arguments.size(); index++) {
            if (arguments.get(index) == expression) {
                argumentIndex = index;
                break;
            }
        }
        if (argumentIndex < 0)
            return false;

        var parameters = executableElement.getParameters();
        if (!executableElement.isVarArgs()) {
            if (argumentIndex >= parameters.size())
                return false;
            return isConstantDescType(parameters.get(argumentIndex).asType(), task, constantDescType);
        }

        int fixed = parameters.size() - 1;
        if (argumentIndex < fixed)
            return isConstantDescType(parameters.get(argumentIndex).asType(), task, constantDescType);
        return parameters.get(fixed).asType() instanceof ArrayType arrayType
                && isConstantDescType(arrayType.getComponentType(), task, constantDescType);
    }

    private static boolean isConstantDescType(@Nullable TypeMirror typeMirror, JavacTask task, @Nullable TypeMirror constantDescType) {
        return typeMirror != null
                && constantDescType != null
                && task.getTypes().isAssignable(task.getTypes().erasure(typeMirror), task.getTypes().erasure(constantDescType));
    }


    private static boolean isPrimitiveRequest(TreePath invocationPath, Trees trees) {
        var parentPath = invocationPath.getParentPath();
        if (parentPath == null || !(parentPath.getLeaf() instanceof TypeCastTree))
            return false;
        var targetType = trees.getTypeMirror(parentPath);
        return targetType != null && targetType.getKind().isPrimitive();
    }


    private static ConstantDesc toEmittedConstant(@Nullable Object resolved) {
        return switch (resolved) {
            case ConstantDesc constantDesc -> constantDesc;
            case Constable constable -> constable.describeConstable()
                    .orElseThrow(() -> new CompileError("Argument to Intrinsics.ldc(...) must evaluate to ConstantDesc"));
            case null, default ->
                    throw new CompileError("Argument to Intrinsics.ldc(...) must evaluate to ConstantDesc");
        };
    }

    private static ResolvedValue evaluateConstantExpression(ExpressionTree expression, TreePath expressionPath, Trees trees, JavacTask task, Map<VariableElement, ResolvedValue> localValues, String failureMessage) {
        try {
            return evaluateExpression(expression, expressionPath, trees, task, localValues);
        } catch (IllegalArgumentException exception) {
            throw new CompileError(failureMessage);
        }
    }


    private static ResolvedValue evaluateExpression(ExpressionTree expression, TreePath expressionPath, Trees trees, JavacTask task, Map<VariableElement, ResolvedValue> localValues) {
        return switch (expression) {
            case ParenthesizedTree parenthesizedTree -> evaluateExpression(parenthesizedTree.getExpression(), new TreePath(expressionPath, parenthesizedTree.getExpression()), trees, task, localValues);
            case TypeCastTree typeCastTree -> castResolvedValue(
                    evaluateExpression(typeCastTree.getExpression(), new TreePath(expressionPath, typeCastTree.getExpression()), trees, task, localValues),
                    trees.getTypeMirror(expressionPath)
            );
            case LiteralTree literalTree -> ResolvedValue.plain(literalTree.getValue());
            case UnaryTree unaryTree when unaryTree.getKind() == Tree.Kind.UNARY_MINUS -> ResolvedValue.plain(negate(
                    evaluateExpression(unaryTree.getExpression(), new TreePath(expressionPath, unaryTree.getExpression()), trees, task, localValues)
                            .requireNonNullValue("Unary minus requires a non-null numeric operand")
            ));
            case MemberSelectTree memberSelectTree when memberSelectTree.getIdentifier().contentEquals("class") -> resolveClassLiteral(expressionPath, trees, task);
            case IdentifierTree _, MemberSelectTree _ -> resolveVariableValue(expressionPath, trees, task, localValues);
            case MethodInvocationTree methodInvocationTree -> invokeMethod(methodInvocationTree, expressionPath, trees, task, localValues);
            case NewArrayTree newArrayTree -> evaluateNewArray(newArrayTree, expressionPath, trees, task, localValues);
            case NewClassTree newClassTree -> invokeConstructor(newClassTree, expressionPath, trees, task, localValues);
            default -> throw new IllegalArgumentException("Unsupported expression inside Intrinsics.ldc(...): " + expression.getKind());
        };
    }

    private static ResolvedValue evaluateNewArray(NewArrayTree newArrayTree, TreePath arrayPath, Trees trees, JavacTask task, Map<VariableElement, ResolvedValue> localValues) {
        var arrayType = trees.getTypeMirror(arrayPath);
        if (!(arrayType instanceof ArrayType modelArrayType))
            throw new IllegalArgumentException("Expected array type while evaluating array expression inside Intrinsics.ldc(...)");

        Class<?> componentClass = runtimeClass(modelArrayType.getComponentType(), task);
        var initializers = newArrayTree.getInitializers();
        if (initializers != null) {
            Object array = Array.newInstance(componentClass, initializers.size());
            for (int index = 0; index < initializers.size(); index++) {
                var initializer = initializers.get(index);
                Object value = evaluateExpression(initializer, new TreePath(arrayPath, initializer), trees, task, localValues).value();
                if (value == null && componentClass.isPrimitive())
                    throw new IllegalArgumentException("Null array initializer cannot be stored into primitive array component type " + componentClass.getName());
                Array.set(array, index, value);
            }
            return ResolvedValue.plain(array);
        }

        if (newArrayTree.getDimensions().size() != 1)
            throw new IllegalArgumentException("Only one-dimensional array creation is supported inside Intrinsics.ldc(...)");
        var dimension = newArrayTree.getDimensions().getFirst();
        Object dimensionValue = evaluateExpression(dimension, new TreePath(arrayPath, dimension), trees, task, localValues).value();
        if (!(dimensionValue instanceof Number number))
            throw new IllegalArgumentException("Array dimension must evaluate to a numeric constant inside Intrinsics.ldc(...)");
        return ResolvedValue.plain(Array.newInstance(componentClass, number.intValue()));
    }

    private static Class<?> runtimeClass(TypeMirror type, JavacTask task) {
        return switch (type.getKind()) {
            case BOOLEAN -> boolean.class;
            case BYTE -> byte.class;
            case SHORT -> short.class;
            case INT -> int.class;
            case LONG -> long.class;
            case CHAR -> char.class;
            case FLOAT -> float.class;
            case DOUBLE -> double.class;
            case ARRAY -> loadRuntimeClass(DescriptorUtils.descriptor(type, task).replace('/', '.'));
            case DECLARED -> loadRuntimeClass((TypeElement) ((DeclaredType) type).asElement(), task);
            default -> throw new IllegalArgumentException("Unsupported type kind for runtime class resolution: " + type.getKind());
        };
    }

    private static Class<?> loadRuntimeClass(TypeElement typeElement, JavacTask task) {
        return loadRuntimeClass(DescriptorUtils.binaryName(typeElement, task));
    }

    private static Class<?> loadRuntimeClass(String className) {
        try {
            return Class.forName(className);
        } catch (ClassNotFoundException exception) {
            throw new IllegalArgumentException("Could not load runtime class while evaluating Intrinsics.ldc(...): " + className, exception);
        }
    }

    private static MethodType executableMethodType(ExecutableElement executableElement, ClassLoader classLoader, JavacTask task) {
        return MethodType.fromMethodDescriptorString(DescriptorUtils.descriptor(executableElement.asType(), task), classLoader);
    }

    private static Object negate(Object value) {
        return switch (value) {
            case Integer integer -> -integer;
            case Long longValue -> -longValue;
            case Float floatValue -> -floatValue;
            case Double doubleValue -> -doubleValue;
            default -> throw new IllegalArgumentException("Unary minus is only supported for int, long, float, and double constants");
        };
    }

    private static @Nullable Object castValue(@Nullable Object value, @Nullable TypeMirror targetType) {
        if (targetType == null)
            return value;
        if (value == null) {
            if (targetType.getKind().isPrimitive())
                throw new IllegalArgumentException("Cannot cast null to primitive type " + targetType);
            return null;
        }
        if (!(value instanceof Number number))
            return value;

        return switch (targetType.getKind()) {
            case BYTE -> number.byteValue();
            case SHORT -> number.shortValue();
            case INT -> number.intValue();
            case LONG -> number.longValue();
            case FLOAT -> number.floatValue();
            case DOUBLE -> number.doubleValue();
            default -> value;
        };
    }

    private static ResolvedValue castResolvedValue(ResolvedValue resolvedValue, TypeMirror targetType) {
        return resolvedValue.withValue(castValue(resolvedValue.value(), targetType));
    }

    private static ResolvedValue resolveVariableValue(TreePath expressionPath, Trees trees, JavacTask task, Map<VariableElement, ResolvedValue> localValues) {
        var element = trees.getElement(expressionPath);
        if (!(element instanceof VariableElement variableElement))
            throw new IllegalArgumentException("Expression does not resolve to a variable: " + expressionPath.getLeaf());

        var localValue = localValues.get(variableElement);
        if (localValue != null)
            return localValue;

        var constantValue = variableElement.getConstantValue();
        if (constantValue != null)
            return ResolvedValue.plain(constantValue);

        if (!variableElement.getModifiers().contains(Modifier.STATIC))
            throw new IllegalArgumentException("Variable is neither cached, compile-time constant, nor static: " + variableElement.getSimpleName());

        try {
            Class<?> ownerClass = loadRuntimeClass(enclosingType(variableElement), task);
            Field field = ownerClass.getDeclaredField(variableElement.getSimpleName().toString());
            field.setAccessible(true);
            return ResolvedValue.plain(field.get(null));
        } catch (ReflectiveOperationException exception) {
            throw new IllegalArgumentException("Could not read static field while evaluating Intrinsics.ldc(...): " + variableElement.getSimpleName(), exception);
        }
    }

    private static ResolvedValue resolveClassLiteral(TreePath expressionPath, Trees trees, JavacTask task) {
        if (!(expressionPath.getLeaf() instanceof MemberSelectTree memberSelectTree))
            throw new IllegalArgumentException("Expected class literal member select while evaluating Intrinsics.ldc(...)");
        var targetElement = trees.getElement(new TreePath(expressionPath, memberSelectTree.getExpression()));
        if (!(targetElement instanceof TypeElement typeElement))
            throw new IllegalArgumentException("Class literal target did not resolve to a type: " + memberSelectTree.getExpression());
        try {
            return ResolvedValue.plain(loadRuntimeClass(typeElement, task));
        } catch (IllegalArgumentException exception) {
            return ResolvedValue.plain(DescriptorUtils.classDesc(typeElement.asType(), task));
        }
    }

    private static ResolvedValue invokeMethod(MethodInvocationTree invocationTree, TreePath invocationPath, Trees trees, JavacTask task, Map<VariableElement, ResolvedValue> localValues) {
        var element = trees.getElement(invocationPath);
        if (!(element instanceof ExecutableElement executableElement))
            throw new IllegalArgumentException("Invocation does not resolve to an executable element: " + invocationTree);

        if (isNestedIntrinsicsLdc(executableElement, task)) {
            if (invocationTree.getArguments().size() != 1)
                throw new IllegalArgumentException("Nested Intrinsics.ldc(...) must have exactly one argument");
            var argument = invocationTree.getArguments().getFirst();
            var argumentPath = new TreePath(invocationPath, argument);
            var resolved = evaluateExpression(argument, argumentPath, trees, task, localValues);
            return resolved.withValue(toEmittedConstant(resolved.value()));
        }

        try {
            if (executableElement.getModifiers().contains(Modifier.STATIC))
                return invokeStaticMethod(executableElement, invocationTree, invocationPath, trees, task, localValues);

            var receiver = resolveReceiver(invocationTree, invocationPath, trees, task, localValues);
            Object receiverValue = receiver.requireNonNullValue("Cannot invoke instance method on null during Intrinsics.ldc resolution");

            if (isDescribeConstableBridge(executableElement)) {
                return switch (receiverValue) {
                    case Constable constable -> new ResolvedValue(constable.describeConstable(), true);
                    case ConstantDesc constantDesc -> new ResolvedValue(Optional.of(constantDesc), true);
                    default -> throw new IllegalArgumentException("describeConstable() receiver does not implement Constable: " + receiverValue.getClass().getName());
                };
            }

            if (isOptionalUnwrap(executableElement)) {
                if (!(receiverValue instanceof Optional<?> optional))
                    throw new IllegalArgumentException("Optional unwrap method resolved on non-Optional receiver: " + receiverValue.getClass().getName());
                Object unwrapped;
                if (executableElement.getSimpleName().contentEquals("get")) {
                    if (optional.isEmpty())
                        throw new IllegalArgumentException(new NoSuchElementException("Optional.get() on empty Optional during Intrinsics.ldc resolution"));
                    unwrapped = optional.get();
                } else {
                    unwrapped = optional.orElseThrow();
                }
                return new ResolvedValue(unwrapped, receiver.liveToDesc());
            }

            Class<?> ownerClass = loadRuntimeClass(enclosingType(executableElement), task);
            MethodType methodType = executableMethodType(executableElement, ownerClass.getClassLoader(), task);
            Method method = ownerClass.getDeclaredMethod(executableElement.getSimpleName().toString(), methodType.parameterArray());
            method.setAccessible(true);
            return ResolvedValue.plain(method.invoke(receiverValue, adaptVarargs(method, invocationArguments(invocationTree.getArguments(), invocationPath, trees, task, localValues))));
        } catch (ReflectiveOperationException exception) {
            throw new IllegalArgumentException("Could not invoke method while evaluating Intrinsics.ldc(...): " + invocationTree, exception);
        }
    }

    private static ResolvedValue invokeStaticMethod(ExecutableElement executableElement, MethodInvocationTree invocationTree, TreePath invocationPath, Trees trees, JavacTask task, Map<VariableElement, ResolvedValue> localValues) throws ReflectiveOperationException {
        Class<?> ownerClass = loadRuntimeClass(enclosingType(executableElement), task);
        MethodType methodType = executableMethodType(executableElement, ownerClass.getClassLoader(), task);
        Method method = ownerClass.getDeclaredMethod(executableElement.getSimpleName().toString(), methodType.parameterArray());
        method.setAccessible(true);
        return ResolvedValue.plain(method.invoke(null, adaptVarargs(method, invocationArguments(invocationTree.getArguments(), invocationPath, trees, task, localValues))));
    }

    private static boolean isDescribeConstableBridge(ExecutableElement executableElement) {
        return executableElement.getSimpleName().contentEquals("describeConstable")
                && executableElement.getParameters().isEmpty()
                && !executableElement.getModifiers().contains(Modifier.STATIC);
    }

    private static boolean isNestedIntrinsicsLdc(ExecutableElement executableElement, JavacTask task) {
        return executableElement.getParameters().size() == 1
                && isIntrinsicsLdc(executableElement, task.getElements().getTypeElement("ga.ozli.intrinsics.api.Intrinsics").asType(), task);
    }

    private static boolean isOptionalUnwrap(ExecutableElement executableElement) {
        if (!executableElement.getParameters().isEmpty() || executableElement.getModifiers().contains(Modifier.STATIC))
            return false;
        if (!executableElement.getSimpleName().contentEquals("get") && !executableElement.getSimpleName().contentEquals("orElseThrow"))
            return false;
        return executableElement.getEnclosingElement() instanceof TypeElement typeElement
                && typeElement.getQualifiedName().contentEquals(Optional.class.getCanonicalName());
    }

    private static ResolvedValue invokeConstructor(NewClassTree newClassTree, TreePath newClassPath, Trees trees, JavacTask task, Map<VariableElement, ResolvedValue> localValues) {
        var element = trees.getElement(newClassPath);
        if (!(element instanceof ExecutableElement executableElement))
            throw new IllegalArgumentException("Constructor call does not resolve to an executable element: " + newClassTree);

        try {
            var arguments = invocationArguments(newClassTree.getArguments(), newClassPath, trees, task, localValues);
            Class<?> ownerClass = loadRuntimeClass(enclosingType(executableElement), task);
            MethodType methodType = executableMethodType(executableElement, ownerClass.getClassLoader(), task);
            Constructor<?> constructor = ownerClass.getDeclaredConstructor(methodType.parameterArray());
            constructor.setAccessible(true);
            return ResolvedValue.plain(constructor.newInstance(adaptVarargs(constructor, arguments)));
        } catch (ReflectiveOperationException exception) {
            throw new IllegalArgumentException("Could not invoke constructor while evaluating Intrinsics.ldc(...): " + newClassTree, exception);
        }
    }

    private static List<@Nullable Object> invocationArguments(List<? extends ExpressionTree> arguments, TreePath invocationPath, Trees trees, JavacTask task, Map<VariableElement, ResolvedValue> localValues) {
        var resolved = new ArrayList<@Nullable Object>(arguments.size());
        for (ExpressionTree argument : arguments) {
            resolved.add(evaluateConstantExpression(
                    argument,
                    new TreePath(invocationPath, argument),
                    trees,
                    task,
                    localValues,
                    "Arguments to Intrinsics.ldc(...) must be constant or effectively final"
            ).value());
        }

        return resolved;
    }

    private static @Nullable Object[] adaptVarargs(Executable executable, List<@Nullable Object> resolved) {
        if (!executable.isVarArgs())
            return resolved.toArray();

        Class<?>[] parameterTypes = executable.getParameterTypes();
        int fixed = parameterTypes.length - 1;
        if (resolved.size() == parameterTypes.length) {
            var lastArgument = resolved.get(fixed);
            if (lastArgument == null || parameterTypes[fixed].isInstance(lastArgument))
                return resolved.toArray();
        }

        @Nullable Object[] adapted = new @Nullable Object[parameterTypes.length];
        for (int index = 0; index < fixed; index++)
            adapted[index] = resolved.get(index);
        Class<?> componentType = parameterTypes[fixed].getComponentType();
        Object varargsArray = Array.newInstance(componentType, resolved.size() - fixed);
        for (int index = fixed; index < resolved.size(); index++) {
            try {
                Array.set(varargsArray, index - fixed, resolved.get(index));
            } catch (IllegalArgumentException exception) {
                Object failedValue = resolved.get(index);
                throw new IllegalArgumentException(componentType.getName() + " <- " + (failedValue == null ? "null" : failedValue.getClass().getName()), exception);
            }
        }
        adapted[fixed] = varargsArray;
        return adapted;
    }

    private static ResolvedValue resolveReceiver(MethodInvocationTree invocationTree, TreePath invocationPath, Trees trees, JavacTask task, Map<VariableElement, ResolvedValue> localValues) {
        if (!(invocationTree.getMethodSelect() instanceof MemberSelectTree memberSelectTree))
            throw new IllegalArgumentException("Expected member-select method invocation while resolving receiver: " + invocationTree);
        return evaluateExpression(memberSelectTree.getExpression(), new TreePath(invocationPath, memberSelectTree.getExpression()), trees, task, localValues);
    }

    private static TypeElement enclosingType(Element element) {
        if (element.getEnclosingElement() instanceof TypeElement typeElement)
            return typeElement;
        throw new IllegalArgumentException("Expected element enclosed by a type: " + element);
    }

    private static void rememberLocalValue(VariableElement variableElement, ExpressionTree initializer, TreePath currentPath, Trees trees, JavacTask task, Map<VariableElement, ResolvedValue> localValues) {
        try {
            localValues.put(variableElement, evaluateExpression(initializer, new TreePath(currentPath, initializer), trees, task, localValues));
        } catch (IllegalArgumentException | CompileError _) {}
    }

    private static void invalidateAssigned(TreePath variablePath, Trees trees, Map<VariableElement, ResolvedValue> localValues) {
        var element = trees.getElement(variablePath);
        if (element instanceof VariableElement variableElement)
            localValues.remove(variableElement);
    }

    /// Stateful scanner for one method body.
    ///
    /// It tracks effectively final local values while collecting one `LdcPlan`
    /// per encountered `Intrinsics.ldc(...)` call.
    private static final class MethodPlanCollector extends TreePathScanner<Void, @Nullable Void> {
        private final JavacTask task;
        private final Trees trees;
        private final TypeMirror intrinsicsClass;
        private final ArrayList<LdcPlan> calls = new ArrayList<>();
        private final HashMap<VariableElement, ResolvedValue> localValues = new HashMap<>();

        private MethodPlanCollector(JavacTask task, Trees trees, TypeMirror intrinsicsClass) {
            this.task = task;
            this.trees = trees;
            this.intrinsicsClass = intrinsicsClass;
        }

        private List<LdcPlan> collect(TreePath methodPath) {
            scan(methodPath, null);
            return calls;
        }

        @Override
        public Void visitAssignment(AssignmentTree node, @Nullable Void unused) {
            invalidateAssigned(new TreePath(getCurrentPath(), node.getVariable()), trees, localValues);
            return super.visitAssignment(node, unused);
        }

        @Override
        public Void visitCompoundAssignment(CompoundAssignmentTree node, @Nullable Void unused) {
            invalidateAssigned(new TreePath(getCurrentPath(), node.getVariable()), trees, localValues);
            return super.visitCompoundAssignment(node, unused);
        }

        @Override
        public Void visitVariable(VariableTree node, @Nullable Void unused) {
            if (node.getInitializer() != null) {
                var element = trees.getElement(getCurrentPath());
                if (element instanceof VariableElement variableElement)
                    rememberLocalValue(variableElement, node.getInitializer(), getCurrentPath(), trees, task, localValues);
            }
            return super.visitVariable(node, unused);
        }

        @Override
        public Void visitUnary(UnaryTree node, @Nullable Void unused) {
            switch (node.getKind()) {
                case PREFIX_INCREMENT, PREFIX_DECREMENT, POSTFIX_INCREMENT, POSTFIX_DECREMENT ->
                        invalidateAssigned(new TreePath(getCurrentPath(), node.getExpression()), trees, localValues);
                default -> {}
            }
            return super.visitUnary(node, unused);
        }

        @Override
        public Void visitMethodInvocation(MethodInvocationTree node, @Nullable Void unused) {
            super.visitMethodInvocation(node, unused);
            var target = trees.getElement(new TreePath(getCurrentPath(), node.getMethodSelect()));
            if (target instanceof ExecutableElement executableElement
                    && (isIntrinsicsLdc(executableElement, intrinsicsClass, task) || isIntrinsicsInvokeDynamic(executableElement, intrinsicsClass, task))) {
                try {
                    var plan = resolveCall(node, getCurrentPath(), trees, task, localValues);
                    if (plan != null)
                        calls.add(plan);
                } catch (CompileError error) {
                    trees.printMessage(Diagnostic.Kind.ERROR, error.getMessage(), node, getCurrentPath().getCompilationUnit());
                }
            }
            return null;
        }
    }
}
