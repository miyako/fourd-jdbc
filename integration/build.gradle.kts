/*
 * HikariCP and Spark on top of the packed driver. The properties are those of core/build.gradle.kts.
 * Spark 3.5 runs on Java 11 and 17; on newer ones its test is skipped.
 */
plugins {
    java
}

val driverJar: FileCollection =
    providers.gradleProperty("driverJar").orNull?.let { rootProject.files(it) }
        ?: files(project(":core").tasks.named("jar"))
val testSupport: FileCollection = files(project(":core").layout.buildDirectory.dir("classes/java/test"))
    .builtBy(":core:testClasses")

dependencies {
    testImplementation(driverJar)
    testImplementation(testSupport)
    testImplementation("com.zaxxer:HikariCP:6.3.3")
    testImplementation("org.apache.spark:spark-sql_2.12:3.5.10")
    testImplementation(platform("org.junit:junit-bom:5.14.5"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 11
    options.encoding = "UTF-8"
}

tasks.test {
    useJUnitPlatform()
    providers.gradleProperty("testJava").orNull?.let {
        val windows = System.getProperty("os.name").lowercase().startsWith("windows")
        executable = file(it).resolve(if (windows) "bin/java.exe" else "bin/java").path
    }
    systemProperty("recordings", layout.projectDirectory.dir("src/test/resources/recordings").asFile.path)
    // what Spark's own launcher passes on Java 17
    jvmArgs(
        listOf(
            "java.lang", "java.lang.invoke", "java.lang.reflect", "java.io", "java.net", "java.nio", "java.util",
            "java.util.concurrent", "java.util.concurrent.atomic", "sun.nio.ch", "sun.nio.cs", "sun.security.action",
            "sun.util.calendar",
        ).map { "--add-opens=java.base/$it=ALL-UNNAMED" },
    )
    maxHeapSize = "1g"
    outputs.upToDateWhen { false }
    testLogging {
        events("failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
