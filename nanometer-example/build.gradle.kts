plugins {
    `java-library`
    application
}

application {
    mainClass.set("com.example.order.OrderApplication")
    applicationDefaultJvmArgs = listOf(
        "-XX:+EnableDynamicAgentLoading",
        "-Djdk.attach.allowAttachSelf=true"
    )
}

val versions: Map<String, String> by rootProject.extra

dependencies {
    api(project(":nanometer-api"))

    testImplementation("se.deversity.async-test-lib:async-test-lib:${versions.getValue("asynctest.version")}")
}
