plugins { kotlin("jvm") }
kotlin { jvmToolchain(17) }

dependencies {
    compileOnly(project(":sdk"))
    compileOnly("org.jsoup:jsoup:1.18.1") // Supplied by AnaStream.
    compileOnly("org.json:json:20240303") // Supplied by Android.
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1") // Supplied by AnaStream.
    testImplementation(project(":sdk"))
    testImplementation("org.jsoup:jsoup:1.18.1")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    testImplementation("junit:junit:4.13.2")
}

tasks.register<JavaExec>("liveSmoke") {
    dependsOn("testClasses")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.anastream.providers.movies123.Movies123LiveSmoke")
    if (project.findProperty("movies123.resolve") == "true") args("--resolve")
}
