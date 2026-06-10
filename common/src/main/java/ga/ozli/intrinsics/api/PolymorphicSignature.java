package ga.ozli.intrinsics.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Target;
import java.lang.invoke.MethodHandle;

/// Indicates that a method has a polymorphic signature, meaning that the caller determines its actual signature.
/// This is similar to the @PolymorphicSignature annotation on invoke methods in [MethodHandle].
/// @see MethodHandle#invokeExact(Object...)
@Target(ElementType.METHOD)
@interface PolymorphicSignature {}
