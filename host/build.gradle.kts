plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

kotlin {
    jvmToolchain(17)
}

application {
    mainClass.set("dev.connpositor.host.MainKt")
    applicationName = "connpositor-host"
}

dependencies {
    implementation(project(":protocol"))
    implementation(libs.coroutines.core)
    implementation(libs.dbus.java.core)
    implementation(libs.dbus.java.unixsocket)
    testImplementation(libs.junit)
}

val probeScripts by tasks.registering(CreateStartScripts::class) {
    mainClass.set("dev.connpositor.host.ProbeClientKt")
    applicationName = "connpositor-probe"
    outputDir = layout.buildDirectory.dir("probe-scripts").get().asFile
    classpath = tasks.named<Jar>("jar").get().outputs.files + configurations.named("runtimeClasspath").get()
}

distributions {
    main {
        contents {
            from(probeScripts) { into("bin") }
        }
    }
}
