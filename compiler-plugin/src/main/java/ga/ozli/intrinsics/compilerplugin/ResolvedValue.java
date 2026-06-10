package ga.ozli.intrinsics.compilerplugin;

import org.jspecify.annotations.Nullable;

/// Value cached while scanning a method body.
///
/// The value may be a literal wrapper, a descriptor object, an `Optional`, or any
/// other intermediate object produced while evaluating a descriptor-building expression.
record ResolvedValue(@Nullable Object value, boolean liveToDesc) {
    static ResolvedValue plain(@Nullable Object value) {
        return new ResolvedValue(value, false);
    }

	ResolvedValue withValue(@Nullable Object nextValue) {
		return new ResolvedValue(nextValue, liveToDesc);
	}

	Object requireNonNullValue(String message) {
		if (value == null)
			throw new IllegalArgumentException(message);
		return value;
	}
}
