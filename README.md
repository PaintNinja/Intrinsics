# Intrinsics

An experimental implementation of [JEP-303](https://openjdk.java.net/jeps/303), which allows Java developers to write
source code that directly translates into InvokeDynamic or LDC ConstantDynamic instructions.

More details and discussion can be found on [the showcase post](https://discord.com/channels/1129059589325852724/1507001672965161041) of the MinecraftForge Discord.

## Project status
The implementation is currently heavily experimental - it's messy and complex but considered functionally stable enough
for production use in the cases this currently covers. Refer to the test sourceset in the compiler-plugin subproject for
some examples.

There are a few limitations to bear in mind with the current approach:
1. Source visibility is required as it uses a mix of javac AST APIs and ow2 ASM APIs.
2. Attempting to resolve a `ConstantDesc` may fail if the type being referred to is one that hasn't been
   compiled yet, such as one within the same compilation unit as the intrinsic usage.
3. Similar to 2, if the `ConstantDesc` is a custom subtype, that type must be compiled before the intrinsic usage is
   attempted to be resolved at compile-time.
4. I rely on https://plugins.gradle.org/plugin/dev.lukebemish.javac-post-processor which touches internal APIs of javac,
   so your mileage may vary depending on your Java version. 25.0.2 is known to work.

I intend on addressing these limitations in the future as long as it doesn't become a slog working on this hobby project.

## Quickstart
Here's a rough reference for setting this up, but double-check the dep coords:
```groovy
plugins {
    id 'multiloader-loader'
    id 'dev.lukebemish.javac-post-processor'
}

repositories {
    mavenCentral()
}

dependencies {
    compileOnly 'ga.ozli.intrinsics:intrinsics:0.1.0-SNAPSHOT'
    annotationProcessor 'dev.lukebemish:javac-post-processor:0.1.4'
    annotationProcessor 'ga.ozli.intrinsics:compiler-plugin:0.1.0-SNAPSHOT'
}

tasks.named('compileJava', JavaCompile) {
    javacPostProcessor { PostProcessorExtension extension ->
        extension.plugins.add('intrinsics')
    }

    // required by dev.lukebemish.javac-post-processor
    options.fork = true
}
```
Note that this project is not yet published to Maven Central and the dependency coordinates may change.

### Usage
Example usage of the intrinsics API:
```java
import ga.ozli.intrinsics.api.Intrinsics;

import java.lang.constant.*;
import java.lang.invoke.StringConcatFactory;

void main() {
    // InvokeDynamic that concatenates a string with a `Boolean` where the Boolean is resolved via ConstantDynamic
    // from the `DynamicCallSiteDesc` returned by `describeConstable()`.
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
                    MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_Boolean),
                    "CONDY resolved boolean: \u0001"
            ),
            (Boolean) Intrinsics.ldc(Boolean.TRUE.describeConstable().orElseThrow())
    ));
}
```

Note that all inputs to the Intrinsics API calls must be constants or refer to constants, be it effectively final local
variables or static final fields. The `describeConstable().orElseThrow()` works here despite being instance methods
because the compiler plugin tracks the constants they're called on and resolves them at compile-time.

Explicit casting of the return values is recommended to help the compiler plugin determine the expected type of the
intrinsic call site. Type mismatches between the expected indy method type and provided types should be caught at
compile-time. Likewise for condy. The compiler plugin also checks that the number of static args matches what's
described by the desc.

There's some handling for boxing/unboxing of primitive types so that i.e. a `Short` can be a condy of either primitive
or boxed type based on the cast, local var type or direct field type. These operations are done inside the condy to
improve performance.

Some `ldc` calls may be inlined if it doesn't need to be a ConstantDynamic. For example, `Intrinsics.ldc("Hello")` will
be written in the bytecode as `ldc "Hello"` without the invokestatic to `Intrinsics.ldc()`. You should avoid using the
Intrinsics API for these cases as it's redundant.
