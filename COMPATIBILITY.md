# Compatibility

| SDK | JVM target | Compiler | Coroutines | JVM core | Gradle wrapper |
| --- | --- | --- | --- | --- | --- |
| 0.1.0 candidate | 17 | Kotlin 2.4.21 | 1.11.0 | 0.1.0 | 9.3.1 |

The public CI matrix targets JDK 17, 21 and 25. The package is for server-side Kotlin/JVM. Android, Kotlin/Native and Kotlin/JS are outside this compatibility matrix. The compiler must understand the published Kotlin metadata. The Java SDK and Spring are independent packages. After publication, Gradle resolves `com.avatcado:avatcado-jvm-core` transitively from the [Avatcado Maven repository](https://www.avatcado.com/maven). Keep the repository exclusive to the `com.avatcado` group. Kotlin, coroutines and Jackson remain on Maven Central.

We follow semantic versioning. Before 1.0, incompatible changes require a new minor release and migration notes. Patch releases preserve source and binary compatibility. After 1.0, breaking changes require a new major release. Deprecations include a replacement in KDoc and the changelog and remain available for at least one full minor release before removal in an eligible breaking release. Parameter names, sealed outcome variants and default behavior are part of the compatibility review.

`checkKotlinAbi` compares the compiled API to [the reviewed baseline](api/avatcado-kotlin.api). Before release, also compare against the latest published tag and recompile the checkout application. This candidate has no prior published baseline. Dependabot opens dependency updates. A new JVM core must pass the shared corpus and installed-client tests for every supported language before promotion.
