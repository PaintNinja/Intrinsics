package ga.ozli.intrinsics;

import ga.ozli.intrinsics.api.Intrinsics;

import java.lang.constant.*;
import java.lang.invoke.StringConcatFactory;

public final class Main {
    static final short TWO = 2;
    void main() {
        int one = 1;
        IO.println(Intrinsics.ldc(one));

        var pointClass = ClassDesc.of("ga.ozli.intrinsics.Point");
        var pointCtor = MethodHandleDesc.ofConstructor(pointClass, ConstantDescs.CD_int, ConstantDescs.CD_int);
        var point = Intrinsics.ldc(DynamicConstantDesc.ofNamed(
                ConstantDescs.BSM_INVOKE,
                "point",
                pointClass,
                pointCtor,
                one,
                (int) TWO
        ));
        IO.println(point);

        MethodHandleDesc packedPointFactory = Intrinsics.ldc(MethodHandleDesc.ofMethod(
                DirectMethodHandleDesc.Kind.STATIC,
                pointClass,
                "fromPacked",
                MethodTypeDesc.of(pointClass, ConstantDescs.CD_long)
        ));
        var packedPoint = Intrinsics.ldc(DynamicConstantDesc.ofNamed(
                ConstantDescs.BSM_INVOKE,
                "packedPoint",
                pointClass,
                packedPointFactory,
                0x0000000100000002L
        ));
        IO.println(packedPoint);

        var str = Intrinsics.ldc("Hello, world!");
        var classRef = Intrinsics.ldc(pointClass);
        IO.println(str);
        IO.println(classRef);

        var liveToDescInteger = Integer.valueOf(3).describeConstable().orElseThrow();
        IO.println(Intrinsics.ldc(liveToDescInteger));
//        var liveToDescIntegerAlias = liveToDescInteger;
//        IO.println(Intrinsics.ldc(liveToDescIntegerAlias));

        /*var notEffectivelyFinal = 10;
        if (System.currentTimeMillis() % 2 == 0) {
            notEffectivelyFinal++;
        }
        var invalidPoint = Intrinsics.ldc(DynamicConstantDesc.ofNamed(
                ConstantDescs.BSM_INVOKE,
                "invalidPoint",
                pointClass,
                pointCtor,
                notEffectivelyFinal,
                2
        ));
        invalidPoint = Intrinsics.ldc(new Point(notEffectivelyFinal, 2).describeConstable().get());*/

        String stringConcat = Intrinsics.invokeDynamic(
                DynamicCallSiteDesc.of(
                        ConstantDescs.ofCallsiteBootstrap(
                                StringConcatFactory.class.describeConstable().orElseThrow(),
                                "makeConcatWithConstants",
                                ConstantDescs.CD_CallSite,
                                ConstantDescs.CD_String,
                                ConstantDescs.CD_Object.arrayType()
                        ),
                        ConstantDescs.DEFAULT_NAME,
                        MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_int),
                        "Hello \u0001"
                ),
                one
        );
        IO.println(stringConcat);

        IO.println((String) Intrinsics.invokeDynamic(
                DynamicCallSiteDesc.of(
                        ConstantDescs.ofCallsiteBootstrap(
                                StringConcatFactory.class.describeConstable().get(),
                                "makeConcatWithConstants",
                                ConstantDescs.CD_CallSite,
                                ConstantDescs.CD_String,
                                ConstantDescs.CD_Object.arrayType()
                        ),
                        ConstantDescs.DEFAULT_NAME,
                        MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_boolean),
                        "CONDY resolved boolean: \u0001"
                ),
                (boolean) Intrinsics.ldc(Boolean.TRUE.describeConstable().orElseThrow())
        ));
    }
}



