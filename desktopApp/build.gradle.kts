plugins {
    alias(libs.plugins.kotlinJvm)
    application
}

kotlin {
    jvmToolchain(21)
}

application {
    mainClass = "io.github.szymonbonkowski.myndhamr.MainKt"
}

dependencies {
    implementation(project(":shared:domain"))
    implementation(project(":shared:project-store"))
    testImplementation(libs.kotlin.testJunit)
}

tasks.register<JavaExec>("generateSparseFixture") {
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "io.github.szymonbonkowski.myndhamr.reconstruction.FixtureProjectMainKt"
    // -PfixtureRender=... -PfixtureScan=...; tooling is kept outside the production CLI.
    args(providers.gradleProperty("fixtureRender").orElse("build/sparse-render").get(),
        providers.gradleProperty("fixtureScan").orElse("build/sparse-fixture.scan3d").get())
}

tasks.register<JavaExec>("sparseBenchmark") {
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "io.github.szymonbonkowski.myndhamr.reconstruction.SparseBenchmarkMainKt"
}

tasks.register<JavaExec>("guidedReplay") {
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "io.github.szymonbonkowski.myndhamr.guided.GuidedReplayMainKt"
    // -Pscan=/absolute/source.scan3d -Psubset=/absolute/derived.scan3d [-Poutput=/absolute/replay.csv]
    args(providers.gradleProperty("scan").orElse("").get(), providers.gradleProperty("subset").orElse("").get(),
        providers.gradleProperty("output").orElse("").get())
}
