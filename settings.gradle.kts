pluginManagement { repositories { gradlePluginPortal(); mavenCentral() } }
dependencyResolutionManagement { repositories { mavenCentral() } }
rootProject.name = "anastream-extentons"
include(":sdk")
file("providers").listFiles()?.filter { it.isDirectory && File(it, "manifest.json").isFile }
    ?.sortedBy { it.name }?.forEach { include(":providers:${it.name}") }
