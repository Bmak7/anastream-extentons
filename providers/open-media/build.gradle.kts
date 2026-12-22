plugins { kotlin("jvm") }
kotlin { jvmToolchain(17) }

dependencies {
    compileOnly(project(":sdk"))
    testImplementation(project(":sdk"))
    testImplementation("junit:junit:4.13.2")
}
