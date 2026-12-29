import java.security.MessageDigest

/*
 *   -PnativeDir=DIR    pack the libraries in DIR/<platform>/ instead of building one for this computer
 *   -PdriverJar=FILE   test this JAR instead of the one built here
 *   -PtestJava=DIR     run the tests with this JDK
 *   -PopensslDir=DIR   a prefix with static OpenSSL libraries
 *   -PnativeLibrary=FILE -Ppreload=FILE   test this library, with the sanitizers' runtime
 */
plugins {
    `java-library`
    `maven-publish`
    signing
}

val sparkVersion = "3.5.10"

base.archivesName = "fourd-jdbc"

java {
    withSourcesJar()
    withJavadocJar()
}

/** The dialect for Spark. It is compiled on its own, as Spark has no module that ours could require. */
val spark: SourceSet = sourceSets.create("spark")

dependencies {
    "sparkCompileOnly"("org.apache.spark:spark-sql_2.12:$sparkVersion")
    testImplementation(platform("org.junit:junit-bom:5.14.5"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 11
    options.encoding = "UTF-8"
    options.compilerArgs.add("-Xlint:all")
}
tasks.compileJava {
    options.compilerArgs.add("-Werror")
}
tasks.named<JavaCompile>("compileSparkJava") {
    options.compilerArgs.add("-Xlint:-classfile") // Spark's annotations are not all there
}
tasks.javadoc {
    (options as StandardJavadocDocletOptions).apply {
        encoding = "UTF-8"
        addStringOption("Xdoclint:all,-missing", "-quiet") // getters have a @return only
        addBooleanOption("Werror", true)
    }
}

tasks.processResources {
    val version = project.version.toString()
    inputs.property("version", version)
    from("src/main/templates") {
        into("io/github/miyako/fourd")
        expand("version" to version)
    }
}

// ---- the native library ----

val system = System.getProperty("os.name").lowercase()
    .let { if (it.startsWith("mac")) "osx" else if (it.startsWith("windows")) "windows" else "linux" }
val architecture = System.getProperty("os.arch").let { if (it == "aarch64" || it == "arm64") "aarch64" else "x86_64" }
val nativeBuild = layout.buildDirectory.dir("native/cmake")

val configureNative = tasks.register<Exec>("configureNative") {
    val arguments = mutableListOf(
        "cmake", "-S", rootProject.file("native").path, "-B", nativeBuild.get().asFile.path,
        "-DCMAKE_BUILD_TYPE=RelWithDebInfo", "-DJAVA_HOME=" + System.getProperty("java.home"),
    )
    providers.gradleProperty("opensslDir").orNull?.let { arguments += "-DOPENSSL_ROOT_DIR=$it" }
    commandLine(arguments)
}
val compileNative = tasks.register<Exec>("compileNative") {
    dependsOn(configureNative)
    commandLine(
        "cmake", "--build", nativeBuild.get().asFile.path, "--config", "RelWithDebInfo",
        "--target", "fourd_jdbc", "--parallel", "4",
    )
}

/** Lays the libraries out as they go into the JAR, each with its SHA-256. */
abstract class PackNative : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val libraries: ConfigurableFileTree

    /** The platform if the libraries are not in a directory with its name. */
    @get:Input
    @get:Optional
    abstract val platform: Property<String>

    @get:OutputDirectory
    abstract val target: DirectoryProperty

    @TaskAction
    fun pack() {
        val root = target.get().asFile
        root.deleteRecursively()
        libraries.visit {
            if (!isDirectory) {
                val directory = root.resolve(platform.orNull ?: file.parentFile.name)
                val copy = file.copyTo(directory.resolve(name))
                val digest = MessageDigest.getInstance("SHA-256").digest(copy.readBytes())
                directory.resolve("$name.sha256").writeText(digest.joinToString("") { "%02x".format(it) } + "\n")
            }
        }
        check(root.exists()) { "no native library in ${libraries.dir}" }
    }
}

val packNative = tasks.register<PackNative>("packNative") {
    val ready = providers.gradleProperty("nativeDir").orNull
    if (ready == null) {
        dependsOn(compileNative)
        libraries.setDir(nativeBuild)
        platform = "$system-$architecture"
        libraries.include("fourd_jdbc.dll", "*/fourd_jdbc.dll", "libfourd_jdbc.dylib", "libfourd_jdbc.so")
    } else {
        libraries.setDir(rootProject.file(ready))
        libraries.include("*/fourd_jdbc.dll", "*/libfourd_jdbc.dylib", "*/libfourd_jdbc.so")
    }
    target = layout.buildDirectory.dir("native/packed")
}

tasks.jar {
    from(spark.output)
    from(packNative) {
        into("io/github/miyako/fourd/native")
    }
    from(rootProject.files("LICENSE", "THIRD_PARTY_NOTICES.md")) {
        into("META-INF")
    }
    manifest.attributes(
        "Implementation-Title" to "fourd-jdbc",
        "Implementation-Version" to project.version,
        // for java -jar; other programs need the option --enable-native-access
        "Enable-Native-Access" to "ALL-UNNAMED",
    )
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
tasks.named<Jar>("sourcesJar") {
    from(spark.allSource)
}

// ---- tests, always against the JAR ----

val driverJar: FileCollection =
    providers.gradleProperty("driverJar").orNull?.let { rootProject.files(it) } ?: files(tasks.jar)

sourceSets.test {
    compileClasspath = driverJar + configurations.testCompileClasspath.get()
    runtimeClasspath = output + driverJar + configurations.testRuntimeClasspath.get()
}

tasks.test {
    useJUnitPlatform()
    providers.gradleProperty("testJava").orNull?.let {
        executable = file(it).resolve(if (system == "windows") "bin/java.exe" else "bin/java").path
    }
    systemProperty("driver.jar", driverJar.singleFile.path)
    systemProperty("driver.version", project.version)
    systemProperty("recordings", layout.projectDirectory.dir("src/test/resources/recordings").asFile.path)
    jvmArgs("-Xcheck:jni")
    providers.gradleProperty("nativeLibrary").orNull?.let { systemProperty("fourd.native.path", it) }
    providers.gradleProperty("preload").orNull?.let {
        environment("LD_PRELOAD", it)
        // The JVM has a use for SIGSEGV, and frees little when it ends.
        environment("ASAN_OPTIONS", "handle_segv=0:handle_sigbus=0:detect_leaks=0:quarantine_size_mb=8:halt_on_error=1")
        environment("UBSAN_OPTIONS", "halt_on_error=1:print_stacktrace=1")
    }
    maxHeapSize = "512m"
    outputs.upToDateWhen { false }
    testLogging {
        events("failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// ---- Maven Central ----

val bundleRepository = layout.buildDirectory.dir("central")

publishing {
    publications.create<MavenPublication>("driver") {
        from(components["java"])
        artifactId = "fourd-jdbc"
        pom {
            name = "fourd-jdbc"
            description = "JDBC driver for the SQL server of 4D"
            url = "https://github.com/miyako/fourd-jdbc"
            licenses {
                license {
                    name = "MIT License"
                    url = "https://opensource.org/license/mit"
                }
            }
            developers {
                developer {
                    id = "miyako"
                    name = "Keisuke Miyako"
                    url = "https://github.com/miyako"
                }
            }
            scm {
                url = "https://github.com/miyako/fourd-jdbc"
                connection = "scm:git:https://github.com/miyako/fourd-jdbc.git"
            }
        }
    }
    repositories.maven {
        name = "bundle"
        url = uri(bundleRepository)
    }
}

/** Central takes signed files only. Without a key the bundle is good for a look. */
signing {
    val key = providers.environmentVariable("MAVEN_SIGNING_KEY").orNull
    isRequired = key != null
    if (key != null) {
        useInMemoryPgpKeys(key, providers.environmentVariable("MAVEN_SIGNING_PASSWORD").orNull)
        sign(publishing.publications)
    }
}

/** What the owner uploads at https://central.sonatype.com. Nothing here uploads it. */
val centralBundle = tasks.register<Zip>("centralBundle") {
    dependsOn("publishDriverPublicationToBundleRepository")
    from(bundleRepository) {
        exclude("**/maven-metadata.xml*")
    }
    archiveFileName = "fourd-jdbc-${project.version}-central.zip"
    destinationDirectory = layout.buildDirectory.dir("distributions")
}
