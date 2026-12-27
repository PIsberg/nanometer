plugins {
    `java-library`
}

val versions: Map<String, String> by rootProject.extra

dependencies {
    api(project(":nanometer-model"))
    api(project(":nanometer-core"))
    api(project(":nanometer-storage"))
    api(project(":nanometer-agent"))
    api(project(":nanometer-visualizer"))

    testImplementation("se.deversity.async-test-lib:async-test-lib:${versions.getValue("asynctest.version")}")
    testImplementation("com.tngtech.archunit:archunit-junit5:${versions.getValue("archunit.version")}")
}
