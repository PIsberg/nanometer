plugins {
    `java-library`
}

val versions: Map<String, String> by rootProject.extra

dependencies {
    api(project(":nanometer-model"))
    api(project(":nanometer-core"))
    api("org.xerial:sqlite-jdbc:${versions.getValue("sqlite.version")}")
}
