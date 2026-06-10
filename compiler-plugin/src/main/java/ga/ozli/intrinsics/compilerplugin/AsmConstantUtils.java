package ga.ozli.intrinsics.compilerplugin;

import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;

import java.lang.constant.*;
import java.util.Arrays;

/// Converts `java.lang.constant` descriptors into the ASM constants used by the
/// bytecode rewriter.
final class AsmConstantUtils {
    private AsmConstantUtils() {}

    static ClassDesc constantType(ConstantDesc constantDesc) {
        return switch (constantDesc) {
            case Integer _ -> ConstantDescs.CD_int;
            case Long _ -> ConstantDescs.CD_long;
            case Float _ -> ConstantDescs.CD_float;
            case Double _ -> ConstantDescs.CD_double;
            case String _ -> ConstantDescs.CD_String;
            case ClassDesc _ -> ConstantDescs.CD_Class;
            case MethodTypeDesc _ -> ConstantDescs.CD_MethodType;
            case DirectMethodHandleDesc _ -> ConstantDescs.CD_MethodHandle;
            case DynamicConstantDesc<?> dynamicConstantDesc -> dynamicConstantDesc.constantType();
        };
    }

    static boolean isReferenceType(ClassDesc classDesc) {
        return switch (classDesc.descriptorString().charAt(0)) {
            case 'L', '[' -> true;
            default -> false;
        };
    }

    static ClassDesc fromCheckcastDescriptor(String descriptor) {
        return ClassDesc.ofDescriptor(descriptor.charAt(0) == '[' ? descriptor : 'L' + descriptor + ';');
    }

    static Object toAsmConstant(ConstantDesc constantDesc) {
        return switch (constantDesc) {
            case Integer _, Long _, Float _, Double _, String _ -> constantDesc;
            case ClassDesc classDesc -> Type.getType(classDesc.descriptorString());
            case MethodTypeDesc methodTypeDesc -> Type.getMethodType(methodTypeDesc.descriptorString());
            case DirectMethodHandleDesc directMethodHandleDesc -> toAsmHandle(directMethodHandleDesc);
            case DynamicConstantDesc<?> dynamicConstantDesc -> new ConstantDynamic(
                    dynamicConstantDesc.constantName(),
                    dynamicConstantDesc.constantType().descriptorString(),
                    toAsmHandle(dynamicConstantDesc.bootstrapMethod()),
                    Arrays.stream(dynamicConstantDesc.bootstrapArgs()).map(AsmConstantUtils::toAsmConstant).toArray()
            );
        };
    }

    static Handle toAsmHandle(DirectMethodHandleDesc methodHandleDesc) {
        return new Handle(
                methodHandleDesc.refKind(),
                Type.getType(methodHandleDesc.owner().descriptorString()).getInternalName(),
                methodHandleDesc.methodName(),
                methodHandleDesc.lookupDescriptor(),
                methodHandleDesc.isOwnerInterface()
        );
    }

    static InvokeDynamicInsnNode toInvokeDynamicInsn(DynamicCallSiteDesc callSiteDesc) {
        if (!(callSiteDesc.bootstrapMethod() instanceof DirectMethodHandleDesc bootstrapMethod))
            throw new IllegalArgumentException("DynamicCallSiteDesc bootstrap method must be a DirectMethodHandleDesc");
        return new InvokeDynamicInsnNode(
                callSiteDesc.invocationName(),
                callSiteDesc.invocationType().descriptorString(),
                toAsmHandle(bootstrapMethod),
                Arrays.stream(callSiteDesc.bootstrapArgs()).map(AsmConstantUtils::toAsmConstant).toArray()
        );
    }

    static DynamicConstantDesc<?> adaptConstant(ConstantDesc value, ClassDesc sourceType, ClassDesc targetType) {
        if (sourceType.equals(targetType))
            throw new IllegalArgumentException("adaptConstant requires different source and target types");

        var boxingAdapter = LdcPlan.PrimitiveAdapter.forBoxing(sourceType, targetType);
        if (boxingAdapter != null)
            return boxingAdapter.box(value);

        return DynamicConstantDesc.ofNamed(
                ConstantDescs.BSM_EXPLICIT_CAST,
                "adaptedValue",
                targetType,
                value
        );
    }
}
