import javax.xml.parsers.DocumentBuilderFactory

/**
 * Dependency versions, read from the Maven parent POM. This build kept its own copy, updates reached
 * only the other one, and CI went on testing Gradle against Byte Buddy 1.14.12 and SQLite 3.45.1.0
 * long after the released artifacts had moved to 1.18.13 and 3.53.4.0.
 */
val versions: Map<String, String> = DocumentBuilderFactory.newInstance().newDocumentBuilder()
    .parse(file("pom.xml")).documentElement
    .getElementsByTagName("properties").item(0).childNodes
    .let { nodes -> (0 until nodes.length).map(nodes::item) }
    .filter { it.nodeName.endsWith(".version") }
    .associate { it.nodeName to it.textContent.trim() }
extra["versions"] = versions

allprojects {
    group = "io.nanometer"
    version = "0.1.0"

    repositories {
        mavenCentral()
        mavenLocal()
    }
}

subprojects {
    if (name == "nanometer-bom") {
        apply(plugin = "java-platform")
        return@subprojects
    }

    apply(plugin = "java-library")

    extensions.configure<JavaPluginExtension> {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(21))
        }
    }

    dependencies {
        val jspecifyVersion = versions.getValue("jspecify.version")
        val spotbugsVersion = versions.getValue("spotbugs.version")
        val vibetagsVersion = versions.getValue("vibetags.version")
        val junitVersion = versions.getValue("junit.version")

        "api"("org.jspecify:jspecify:$jspecifyVersion")
        "compileOnly"("com.github.spotbugs:spotbugs-annotations:$spotbugsVersion")
        "compileOnly"("se.deversity.vibetags:vibetags-annotations:$vibetagsVersion")
        "annotationProcessor"("se.deversity.vibetags:vibetags-processor:$vibetagsVersion")

        "testImplementation"("org.junit.jupiter:junit-jupiter:$junitVersion")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }

    tasks.withType<JavaCompile> {
        options.encoding = "UTF-8"
        options.compilerArgs.add("-Avibetags.root=${rootProject.projectDir.absolutePath}")
    }

    tasks.withType<Test> {
        useJUnitPlatform()
        systemProperty("license.mock.mode", "true")
        jvmArgs(
            "-XX:+EnableDynamicAgentLoading",
            "-Djdk.attach.allowAttachSelf=true"
        )

        // *IT classes inspect and run the shaded uber-JAR, which only the Maven build produces;
        // this build performs no shading at all. Maven keeps them out of surefire by naming
        // convention and runs them under failsafe after package. Gradle's test task scans every
        // test class, so it has to be told, or it runs them with no artifact to point at and they
        // fail on a missing system property.
        //
        // They are excluded rather than made to skip on purpose: under Maven these must fail loudly
        // if the artifact or the property is missing, because a gate that quietly skips proves
        // nothing.
        exclude("**/*IT.class")
    }
}
