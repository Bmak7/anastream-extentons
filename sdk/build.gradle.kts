plugins { kotlin("jvm") }
kotlin { jvmToolchain(17) }
tasks.jar { archiveFileName.set("anastream-extension-api-1.jar") }
