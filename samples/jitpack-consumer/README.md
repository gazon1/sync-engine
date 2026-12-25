# JitPack consumer sample

A standalone Gradle build that resolves the published Sync Engine coordinates from
[JitPack](https://jitpack.io/) - no local staging repository, Maven Local, project dependency,
included build or checkout of this repository. It compiles real JVM and Android main/test
sources, runs their tests, and verifies the resolved classpaths:

| Target | Verified configurations | Expected published variants |
|---|---|---|
| JVM | `compileClasspath`, `runtimeClasspath`, `testCompileClasspath`, `testRuntimeClasspath` | `sync-contract-jvm` (jar), `sync-engine-jvm` (jar) |
| Android | `debugCompileClasspath`, `debugRuntimeClasspath`, `debugUnitTestCompileClasspath`, `debugUnitTestRuntimeClasspath` (external artifacts via a project-component-filtered artifact view) | `sync-contract-android` (AAR), `sync-engine-android` (AAR) |

The `verifyJitpackClasspaths` tasks assert the exact requested version on every resolved
`com.github.gazon1.sync-engine` module, check the transitive dependency
`:sync-engine` -> `:sync-contract`, and reject Android AARs on JVM classpaths.

The probes verify that the published artifacts are on the classpath of a real consumer build
and that the published contract is usable from the outside: a consumer implements the wall
clock and the monotonic clock ports of the contract and builds its own scope. The scenario
that runs the engine itself lives in `samples/local-consumer`, which resolves the same two
artifacts from a staging repository of the library build.

Run it from the repository root against an immutable tag (or a commit for pre-release checks):

```sh
JITPACK_VERSION=vX.Y.Z scripts/test-jitpack-consumer.sh
```

The same build can be copied out of the repository into any directory; it only needs the
JitPack repository and the `jitpackVersion` Gradle property.
