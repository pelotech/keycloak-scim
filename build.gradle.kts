import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat

plugins {
    java
    alias(libs.plugins.shadow)
    alias(libs.plugins.openrewrite)
}

group = "sh.libre.scim"
version = "1.11.0" // x-release-please-version
description = "keycloak-scim"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

rewrite {
    activeRecipe(
        "org.openrewrite.staticanalysis.CodeCleanup",
        "org.openrewrite.staticanalysis.JavaApiBestPractices",
    )
    activeStyle("org.openrewrite.java.IntelliJ")
}

repositories {
    mavenCentral()
}

val integrationTest by sourceSets.creating {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}

val perfTest by sourceSets.creating {
    compileClasspath += sourceSets.main.get().output + integrationTest.output
    runtimeClasspath += sourceSets.main.get().output + integrationTest.output
}

configurations {
    testImplementation {
        extendsFrom(configurations.compileOnly.get())
    }
    named(integrationTest.implementationConfigurationName) {
        extendsFrom(configurations.testImplementation.get())
    }
    named(integrationTest.runtimeOnlyConfigurationName) {
        extendsFrom(configurations.testRuntimeOnly.get())
    }
    named(perfTest.implementationConfigurationName) {
        extendsFrom(configurations.getByName(integrationTest.implementationConfigurationName))
    }
    named(perfTest.runtimeOnlyConfigurationName) {
        extendsFrom(configurations.getByName(integrationTest.runtimeOnlyConfigurationName))
    }
}

dependencies {
    rewrite(platform(libs.openrewrite.recipe.bom))
    rewrite("org.openrewrite.recipe:rewrite-migrate-java")

    compileOnly(libs.opentelemetry.api)
    compileOnly(libs.keycloak.core)
    compileOnly(libs.keycloak.server.spi)
    compileOnly(libs.keycloak.server.spi.private)
    compileOnly(libs.keycloak.services)
    compileOnly(libs.keycloak.model.jpa)
    compileOnly(libs.keycloak.ldap.federation)
    compileOnly(libs.guava)
    // Keycloak ships Micrometer. Its Prometheus registry serves the meters on /metrics.
    compileOnly(libs.micrometer.core)

    implementation(libs.resilience4j.retry)
    implementation(libs.jakarta.ws.rs)
    implementation(libs.jakarta.persistence)
    implementation(libs.scim.sdk.common)
    implementation(libs.commons.lang3)

    testImplementation(libs.assertj)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.mockito.core)
    testImplementation(libs.mockito.junit.jupiter)
    testImplementation(libs.wiremock)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    add(integrationTest.implementationConfigurationName, libs.keycloak.admin.client)
    add(integrationTest.implementationConfigurationName, libs.testcontainers.core)
    add(integrationTest.implementationConfigurationName, libs.testcontainers.junit)
    add(integrationTest.implementationConfigurationName, libs.testcontainers.keycloak)
    add(integrationTest.implementationConfigurationName, libs.wiremock)
    add(integrationTest.implementationConfigurationName, libs.awaitility)
    add(integrationTest.implementationConfigurationName, libs.nimbus.jose.jwt)
    add(integrationTest.runtimeOnlyConfigurationName, libs.slf4j.simple)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // Print the cause of a failure on the console. A rare failure is then
    // visible without the report files.
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// The integration and perf tests run Keycloak from one image, built here once
// per run: -Dkeycloak.image with the plugin JAR and the Keycloak build step
// done. The tag is a hash of the inputs, so a changed JAR gives a new image.
val itBaseImage = System.getProperty("keycloak.image") ?: "quay.io/keycloak/keycloak:26.5.7"
val itDockerfile = file("src/integrationTest/docker/Dockerfile")
val itImageTag = providers.provider {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(tasks.named<Jar>("shadowJar").get().archiveFile.get().asFile.readBytes())
    digest.update(itDockerfile.readBytes())
    digest.update(itBaseImage.toByteArray())
    "keycloak-scim-it:" + HexFormat.of().formatHex(digest.digest()).take(16)
}
val integrationTestImage = tasks.register<Exec>("integrationTestImage") {
    description = "Builds the Keycloak image for the integration tests."
    group = "verification"
    dependsOn("prepareDockerContext")
    doFirst {
        commandLine("docker", "build", "-q", "-t", itImageTag.get(), "--build-arg", "KEYCLOAK_IMAGE=$itBaseImage",
            "-f", itDockerfile.path, layout.buildDirectory.dir("docker").get().asFile.path)
    }
}

tasks.register<Test>("integrationTest") {
    description = "Runs integration tests."
    group = "verification"
    testClassesDirs = integrationTest.output.classesDirs
    classpath = integrationTest.runtimeClasspath
    shouldRunAfter(tasks.test)
    dependsOn(tasks.named("shadowJar"), integrationTestImage)
    val shadowJarTask = tasks.named<Jar>("shadowJar")
    // docker-java ships with a default API version (1.32) that modern Docker
    // Engines reject. Pin to a version that all currently-supported engines accept.
    systemProperty("api.version", "1.43")
    // Each fork has its own containers, network, and WireMock port, so
    // classes can run side by side. A class starts the directory server and
    // the SCIM sink it uses, and stops them after. One fork per two cores,
    // at most six: two on a 4-vCPU CI runner, where each fork also holds a
    // Keycloak heap. On a 14-core laptop, six forks ran the suite about 15%
    // faster than four.
    //
    // Two settings tune this:
    //   -PitForks=N              forks at a time (default: as above). Use 1
    //                            when Docker has little CPU or memory.
    //   -PitSharedKeycloak=false a Keycloak per class, in a fresh JVM per
    //                            class: full isolation, about 30% slower.
    //                            The default (true) keeps one Keycloak per
    //                            fork across classes; each class deletes its
    //                            realms at the end.
    maxParallelForks = providers.gradleProperty("itForks").map(String::toInt)
        .getOrElse((Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 6))
    val sharedKeycloak = providers.gradleProperty("itSharedKeycloak").map(String::toBoolean).getOrElse(true)
    forkEvery = if (sharedKeycloak) 0 else 1
    systemProperty("it.sharedKeycloak", sharedKeycloak.toString())
    // Forward the Keycloak image override (used by the CI matrix), so a new
    // image runs the tests again, and any other -D properties whose names we
    // deliberately accept.
    // A short it.roles.refreshDelaySeconds lets role refreshes leak between
    // test classes on the shared container. Use it only for debugging.
    listOf("keycloak.image", "it.roles.refreshDelaySeconds").forEach { prop ->
        System.getProperty(prop)?.let { systemProperty(prop, it) }
    }
    // -PitShard=I/N runs only shard I (0-based) of N, for parallel CI jobs.
    // Classes go longest first to the lightest shard, by the times in
    // src/integrationTest/shard-weights.txt.
    providers.gradleProperty("itShard").orNull?.let { shard ->
        val (index, count) = shard.split("/").map(String::toInt)
        require(count >= 1 && index in 0 until count) { "itShard must be I/N with 0 <= I < N, not $shard" }
        val weights = file("src/integrationTest/shard-weights.txt").readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .associate { line -> line.split(" ").let { it[0] to it[1].toInt() } }
        val classes = fileTree("src/integrationTest/java") { include("**/*IT.java") }
            .map { it.nameWithoutExtension }
            .sortedWith(compareByDescending<String> { weights[it] ?: 10 }.thenBy { it })
        val load = IntArray(count)
        val mine = mutableSetOf<String>()
        classes.forEach { name ->
            val lightest = load.indices.minBy { load[it] }
            load[lightest] += weights[name] ?: 10
            if (lightest == index) mine += name
        }
        logger.lifecycle("Integration test shard $shard (${load[index]} of ${load.sum()} seconds): ${mine.sorted()}")
        exclude { it.name.endsWith("IT.class") && it.name.removeSuffix(".class") !in mine }
    }
    doFirst {
        systemProperty("keycloak.plugin.jar", shadowJarTask.get().archiveFile.get().asFile.absolutePath)
        systemProperty("it.keycloak.image", itImageTag.get())
    }
}

// Performance/scale tests. Deliberately NOT part of `check` — they run for
// many minutes, allocate larger Keycloak heaps, and are intended for ad-hoc
// invocation when measuring or re-measuring. Invoke with `./gradlew
// performanceTest`. Reports land under build/reports/perf/.
tasks.register<Test>("performanceTest") {
    description = "Runs scale/perf tests against a real Keycloak + LDAP + SCIM stack."
    group = "verification"
    testClassesDirs = perfTest.output.classesDirs
    classpath = perfTest.runtimeClasspath
    dependsOn(tasks.named("shadowJar"), integrationTestImage)
    val shadowJarTask = tasks.named<Jar>("shadowJar")
    systemProperty("api.version", "1.43")
    // Each perf test class spins up its own stack; sequential per-class JVMs
    // for the same reasons as integrationTest.
    maxParallelForks = 1
    forkEvery = 1
    // Generous default; individual scenarios can stretch toward this when
    // exercising large user cohorts.
    timeout.set(Duration.ofMinutes(30))
    // Forward selected -D system properties from the gradle invocation to
    // the test JVM. Without this, `-Dperf.userCount=10000` would be set on
    // the gradle daemon but invisible to Integer.getInteger() inside tests.
    listOf(
        "perf.userCount", "perf.scimSinkLatencyMs", "perf.membershipCount", "it.roles.refreshDelaySeconds",
        "perf.migration.users", "perf.migration.concurrency", "perf.migration.patchDelayMs", "perf.migration.runs",
        "perf.migration.coalesceSeconds",
    ).forEach { prop ->
        System.getProperty(prop)?.let { systemProperty(prop, it) }
    }
    // A perf run measures role refreshes on the shared container, so the
    // delay is short there unless the caller sets it.
    if (System.getProperty("it.roles.refreshDelaySeconds") == null) {
        systemProperty("it.roles.refreshDelaySeconds", "1")
    }
    // Always re-run perf tests (their inputs are wall-clock-sensitive,
    // not source-driven, and gradle's UP-TO-DATE check would otherwise
    // skip a re-measurement).
    outputs.upToDateWhen { false }
    doFirst {
        systemProperty("keycloak.plugin.jar", shadowJarTask.get().archiveFile.get().asFile.absolutePath)
        systemProperty("it.keycloak.image", itImageTag.get())
        systemProperty("perf.report.dir", layout.buildDirectory.dir("reports/perf").get().asFile.absolutePath)
    }
}

tasks.check {
    dependsOn("integrationTest")
}

// Reproducible archives: identical inputs produce identical outputs (same
// JAR sha256 across builds). Drops file mtimes inside archives and pins
// entry order. Trade-off is purely cosmetic (mtimes inside the JAR no
// longer reflect "when this was built"); for an artifact pinned by digest
// in production, that's a feature, not a loss.
tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

// Stages the shaded JAR under build/docker/ with a stable, version-less
// filename. Operators reference the version via the OCI image tag — no
// need to repeat it in the path inside the image.
tasks.register<Copy>("prepareDockerContext") {
    description = "Stages the shaded JAR for Docker image build."
    group = "distribution"
    dependsOn(tasks.named("shadowJar"))
    from(tasks.named<Jar>("shadowJar"))
    rename { "keycloak-scim.jar" }
    into(layout.buildDirectory.dir("docker"))
}
