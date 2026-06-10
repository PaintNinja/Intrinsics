package ga.ozli.intrinsics.compilerplugin;

import org.jspecify.annotations.Nullable;

import java.lang.constant.ConstantDesc;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.DynamicConstantDesc;
import java.lang.constant.DynamicCallSiteDesc;
import java.lang.constant.MethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import org.objectweb.asm.Type;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/// Rewrite plan for a single `Intrinsics.ldc(...)` call.
///
/// The resolver computes the final `ConstantDesc`, and the bytecode rewriter
/// replaces the runtime `ConstantDesc` construction with an `ldc` of the
/// described constant.
sealed interface LdcPlan {
    record PassThroughArgument() implements LdcPlan {}

    /// `bootstrap` is fully constant (condy-style static material). `dynamicArguments` describe each
    /// invocation parameter: inlined constants from nested `Intrinsics.ldc(...)`, or runtime values.
    record InvokeDynamic(DynamicCallSiteDesc bootstrap, List<InvokeDynamicArgument> dynamicArguments) implements LdcPlan {}

    /// Per-parameter plan for the dynamic (non-bootstrap) args of `Intrinsics.invokeDynamic(...)`.
    sealed interface InvokeDynamicArgument {
        /// Non-constant or unknown shape: keep existing bytecode that produces this argument.
        record Runtime() implements InvokeDynamicArgument {}

        /// Nested `Intrinsics.ldc(...)` folded to an `ldc` at the invokeDynamic call site.
        record InlineConstant(EmitConstant constant) implements InvokeDynamicArgument {}
    }

    record EmitConstant(ConstantDesc constant, boolean primitiveRequest, @Nullable PrimitiveAdapter primitiveAdapter) implements LdcPlan {
        ConstantDesc constantForBytecode() {
            var adapter = primitiveAdapter;
            return adapter != null && !primitiveRequest
                    ? AsmConstantUtils.adaptConstant(constant, adapter.primitiveClassDesc(), adapter.wrapperClassDesc())
                    : constant;
        }

        boolean requiresPrimitiveCleanup() {
            return primitiveAdapter != null && primitiveRequest;
        }
    }

    enum PrimitiveAdapter {
        BOOLEAN(ConstantDescs.CD_Boolean, ConstantDescs.CD_boolean),
        BYTE(ConstantDescs.CD_Byte, ConstantDescs.CD_byte),
        SHORT(ConstantDescs.CD_Short, ConstantDescs.CD_short),
        CHARACTER(ConstantDescs.CD_Character, ConstantDescs.CD_char),
        INTEGER(ConstantDescs.CD_Integer, ConstantDescs.CD_int),
        LONG(ConstantDescs.CD_Long, ConstantDescs.CD_long),
        FLOAT(ConstantDescs.CD_Float, ConstantDescs.CD_float),
        DOUBLE(ConstantDescs.CD_Double, ConstantDescs.CD_double);

        private static final Map<String, PrimitiveAdapter> BY_WRAPPER_DESCRIPTOR = byDescriptor(PrimitiveAdapter::wrapperClassDesc);
        private static final Map<String, PrimitiveAdapter> BY_PRIMITIVE_DESCRIPTOR = byDescriptor(PrimitiveAdapter::primitiveClassDesc);

        private final ClassDesc wrapperClassDesc;
        private final ClassDesc primitiveClassDesc;
        private final String wrapperInternalName;
        private final String primitiveDescriptor;
        private final String unboxMethodName;

        PrimitiveAdapter(ClassDesc wrapperClassDesc, ClassDesc primitiveClassDesc) {
            this.wrapperClassDesc = wrapperClassDesc;
            this.primitiveClassDesc = primitiveClassDesc;
            var descriptor = wrapperClassDesc.descriptorString();
            this.wrapperInternalName = descriptor.substring(1, descriptor.length() - 1);
            this.primitiveDescriptor = primitiveClassDesc.descriptorString();
            this.unboxMethodName = switch (primitiveDescriptor) {
                case "Z" -> "booleanValue";
                case "B" -> "byteValue";
                case "S" -> "shortValue";
                case "C" -> "charValue";
                case "I" -> "intValue";
                case "J" -> "longValue";
                case "F" -> "floatValue";
                case "D" -> "doubleValue";
                default -> throw new IllegalStateException("Unsupported primitive descriptor: " + primitiveDescriptor);
            };
        }

        String wrapperInternalName() {
            return wrapperInternalName;
        }

        ClassDesc wrapperClassDesc() {
            return wrapperClassDesc;
        }

        ClassDesc primitiveClassDesc() {
            return primitiveClassDesc;
        }

        String primitiveDescriptor() {
            return primitiveDescriptor;
        }

        String unboxMethodName() {
            return unboxMethodName;
        }

        DynamicConstantDesc<?> box(ConstantDesc value) {
            return DynamicConstantDesc.ofNamed(
                    ConstantDescs.BSM_INVOKE,
                    "boxed",
                    wrapperClassDesc,
                    MethodHandleDesc.ofMethod(
                            DirectMethodHandleDesc.Kind.STATIC,
                            wrapperClassDesc,
                            "valueOf",
                            MethodTypeDesc.of(wrapperClassDesc, primitiveClassDesc)
                    ),
                    value
            );
        }

        static @Nullable PrimitiveAdapter forResolvedValue(@Nullable Object resolved) {
            return switch (resolved) {
                case DynamicConstantDesc<?> dynamicConstantDesc ->
                        forPrimitiveDescriptor(dynamicConstantDesc.constantType().descriptorString());
                case null -> null;
                default -> BY_WRAPPER_DESCRIPTOR.get(resolved.getClass().descriptorString());
            };
        }

        static @Nullable PrimitiveAdapter forPrimitiveDescriptor(String descriptor) {
            return BY_PRIMITIVE_DESCRIPTOR.get(descriptor);
        }

        static @Nullable PrimitiveAdapter forBoxing(ClassDesc sourceType, ClassDesc targetType) {
            var adapter = BY_WRAPPER_DESCRIPTOR.get(targetType.descriptorString());
            return adapter != null && adapter.primitiveClassDesc.equals(sourceType) ? adapter : null;
        }

        static @Nullable PrimitiveAdapter forBoxingCall(String ownerInternalName, String methodName, String methodDescriptor) {
            if (!"valueOf".equals(methodName))
                return null;
            for (var adapter : values()) {
                if (adapter.wrapperInternalName.equals(ownerInternalName)
                        && methodDescriptor.equals('(' + adapter.primitiveDescriptor + ")L" + adapter.wrapperInternalName + ';'))
                    return adapter;
            }
            return null;
        }

        static @Nullable PrimitiveAdapter forExpectedAsmType(Type expectedType) {
            return switch (expectedType.getSort()) {
                case Type.BOOLEAN -> BOOLEAN;
                case Type.BYTE -> BYTE;
                case Type.SHORT -> SHORT;
                case Type.CHAR -> CHARACTER;
                case Type.INT -> INTEGER;
                case Type.LONG -> LONG;
                case Type.FLOAT -> FLOAT;
                case Type.DOUBLE -> DOUBLE;
                default -> null;
            };
        }

        private static Map<String, PrimitiveAdapter> byDescriptor(Function<PrimitiveAdapter, ClassDesc> descriptorSelector) {
            return Arrays.stream(values())
                    .collect(Collectors.toUnmodifiableMap(adapter -> descriptorSelector.apply(adapter).descriptorString(), Function.identity()));
        }
    }
}
