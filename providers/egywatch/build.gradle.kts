plugins { kotlin("jvm") }
kotlin { jvmToolchain(17) }

dependencies {
    compileOnly(project(":sdk"))
    compileOnly("org.json:json:20240303") // Android supplies org.json at runtime.
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1") // Supplied by AnaStream.
    testImplementation(project(":sdk"))
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    testImplementation("junit:junit:4.13.2")
}

// Explicit network smoke test, separate from deterministic CI fixture tests.
tasks.register<JavaExec>("liveSmoke") {
    dependsOn("testClasses")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.anastream.providers.egywatch.EgyWatchLiveSmoke")
    if (project.findProperty("egywatch.resolve") == "true") args("--resolve")
}
