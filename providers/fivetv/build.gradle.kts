plugins { kotlin("jvm") }
kotlin { jvmToolchain(17) }

dependencies {
    compileOnly(project(":sdk"))
    compileOnly("org.jsoup:jsoup:1.18.1") // Supplied by AnaStream.
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    testImplementation(project(":sdk"))
    testImplementation("org.jsoup:jsoup:1.18.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    testImplementation("junit:junit:4.13.2")
}

tasks.register<JavaExec>("liveSmoke") {
    dependsOn("testClasses")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.anastream.providers.fivetv.FiveTvLiveSmoke")
    if (project.findProperty("fivetv.resolve") == "true") args("--resolve")
}
