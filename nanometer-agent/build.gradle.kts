plugins {
    `java-library`
}

val versions: Map<String, String> by rootProject.extra

dependencies {
    api(project(":nanometer-model"))
    api(project(":nanometer-core"))
    api("net.bytebuddy:byte-buddy:${versions.getValue("bytebuddy.version")}")
    api("net.bytebuddy:byte-buddy-agent:${versions.getValue("bytebuddy.version")}")
}
