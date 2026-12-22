import java.io.ByteArrayOutputStream
import java.util.zip.ZipFile

plugins { kotlin("jvm") }
kotlin { jvmToolchain(17) }
tasks.jar { archiveFileName.set("anastream-extension-api-1.jar") }

val sdkJavap = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(17)) }
val checkApi by tasks.registering {
    dependsOn("jar")
    inputs.file("api/api-1.txt")
    doLast {
        val archive = tasks.named<Jar>("jar").get().archiveFile.get().asFile
        val classes = ZipFile(archive).use { zip -> zip.entries().asSequence()
            .map { it.name }.filter { it.endsWith(".class") }.sorted()
            .map { it.removeSuffix(".class").replace('/', '.') }.toList() }
        val output = ByteArrayOutputStream()
        exec {
            commandLine(listOf(sdkJavap.get().metadata.installationPath.file("bin/javap").asFile.absolutePath,
                "-public", "-classpath", archive.absolutePath) + classes)
            standardOutput = output
        }
        check(output.toString(Charsets.UTF_8).replace("\r\n", "\n") == file("api/api-1.txt").readText()) {
            "Extension API 1 changed. Preserve its ABI or introduce a new API version; do not overwrite the API-1 baseline."
        }
    }
}
tasks.named("check") { dependsOn(checkApi) }
