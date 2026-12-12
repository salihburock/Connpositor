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

tasks.test {
    // Tests must never touch the settings, keys or plugin sockets of the person running them.
    val xdg = layout.buildDirectory.dir("tmp/xdg").get().asFile
    environment("XDG_CONFIG_HOME", "$xdg/config")
    environment("XDG_RUNTIME_DIR", "$xdg/run")
    doFirst { listOf("config", "run").forEach { xdg.resolve(it).mkdirs() } }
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
