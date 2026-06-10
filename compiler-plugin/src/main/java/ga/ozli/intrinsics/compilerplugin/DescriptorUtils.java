package ga.ozli.intrinsics.compilerplugin;

import com.sun.source.util.JavacTask;

import javax.lang.model.element.TypeElement;
import javax.lang.model.type.*;
import java.lang.constant.ClassDesc;

/// Small shared helpers for translating javac types into JVM descriptors and `ClassDesc`s.
final class DescriptorUtils {
    private DescriptorUtils() {}

    static ClassDesc classDesc(TypeMirror type, JavacTask task) {
        return ClassDesc.ofDescriptor(descriptor(type, task));
    }

    static TypeMirror typeMirror(ClassDesc classDesc, JavacTask task) {
        return typeMirror(classDesc.descriptorString(), task);
    }

    static String binaryName(TypeElement typeElement, JavacTask task) {
        return task.getElements().getBinaryName(typeElement).toString();
    }

    static String descriptor(TypeMirror type, JavacTask task) {
        return switch (type.getKind()) {
            case TypeKind.EXECUTABLE -> {
                var executableType = (ExecutableType) task.getTypes().erasure(type);
                StringBuilder builder = new StringBuilder("(");
                for (TypeMirror parameterType : executableType.getParameterTypes()) {
                    builder.append(descriptor(parameterType, task));
                }
                yield builder.append(')').append(descriptor(executableType.getReturnType(), task)).toString();
            }
            case TypeKind.ARRAY -> '[' + descriptor(((ArrayType) type).getComponentType(), task);
            case TypeKind.DECLARED -> {
                var typeElement = (TypeElement) ((DeclaredType) type).asElement();
                yield 'L' + task.getElements().getBinaryName(typeElement).toString().replace('.', '/') + ';';
            }
            case TypeKind.VOID -> "V";
            default -> {
                if (type.getKind().isPrimitive())
                    yield switch (type.getKind()) {
                        case BOOLEAN -> "Z";
                        case BYTE -> "B";
                        case SHORT -> "S";
                        case INT -> "I";
                        case LONG -> "J";
                        case CHAR -> "C";
                        case FLOAT -> "F";
                        case DOUBLE -> "D";
                        default -> throw new IllegalArgumentException("Unsupported primitive type kind in descriptor translation: " + type.getKind());
                    };
                throw new IllegalArgumentException("Unsupported type kind in descriptor translation: " + type.getKind());
            }
        };
    }

    private static TypeMirror typeMirror(String descriptor, JavacTask task) {
        var types = task.getTypes();
        return switch (descriptor.charAt(0)) {
            case '[' -> types.getArrayType(typeMirror(descriptor.substring(1), task));
            case 'L' -> {
                String binaryName = descriptor.substring(1, descriptor.length() - 1).replace('/', '.');
                var typeElement = task.getElements().getTypeElement(binaryName);
                if (typeElement == null)
                    throw new IllegalArgumentException("Cannot resolve type mirror for descriptor: " + descriptor);
                yield typeElement.asType();
            }
            case 'Z' -> types.getPrimitiveType(TypeKind.BOOLEAN);
            case 'B' -> types.getPrimitiveType(TypeKind.BYTE);
            case 'S' -> types.getPrimitiveType(TypeKind.SHORT);
            case 'I' -> types.getPrimitiveType(TypeKind.INT);
            case 'J' -> types.getPrimitiveType(TypeKind.LONG);
            case 'C' -> types.getPrimitiveType(TypeKind.CHAR);
            case 'F' -> types.getPrimitiveType(TypeKind.FLOAT);
            case 'D' -> types.getPrimitiveType(TypeKind.DOUBLE);
            case 'V' -> types.getNoType(TypeKind.VOID);
            default -> throw new IllegalArgumentException("Cannot resolve type mirror for descriptor: " + descriptor);
        };
    }
}
