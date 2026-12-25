package sample.jitpack.android

// Compiles a representative Android consumer against the published Sync Engine artifacts and
// proves at runtime that the published Android variants really are on the consumer's classpath.
//
// The published modules carry no public API yet (the synchronization contract is still being
// defined), so this probe asserts the distribution contract - the JitPack artifacts are on the
// classpath of an ordinary Android consumer - instead of calling library types. The first
// public API usage will be added here.
object AndroidConsumerProbe {
    /**
     * The artifacts Gradle resolved for the consumer's unit-test runtime classpath.
     *
     * The Android unit-test runner does not expose the resolved classpath as
     * `java.class.path`, so the build hands the resolved artifact names to the test through
     * the `jitpack.runtimeArtifacts` system property.
     */
    fun publishedArtifactsOnClasspath(): List<String> =
        (System.getProperty("jitpack.runtimeArtifacts") ?: "")
            .split(",")
            .filter { it.isNotBlank() }
}
