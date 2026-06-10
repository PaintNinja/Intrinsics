package ga.ozli.intrinsics;

import java.lang.constant.*;
import java.util.Optional;

public record Point(int x, int y) implements Constable {
    @Override
    public Optional<? extends ConstantDesc> describeConstable() {
        var pointDesc = Point.class.describeConstable().orElseThrow();

        return Optional.of(DynamicConstantDesc.ofNamed(
                ConstantDescs.BSM_INVOKE,
                toString(),
                pointDesc,
                MethodHandleDesc.ofConstructor(
                        pointDesc,
                        ConstantDescs.CD_int,
                        ConstantDescs.CD_int
                ),
                x, y
        ));
    }

    public static Point fromPacked(long packed) {
        int x = (int) (packed >> 32);
        int y = (int) (packed & 0xFFFFFFFFL);
        return new Point(x, y);
    }
}
