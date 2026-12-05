plugins {
    alias(libs.plugins.shadow)
}

dependencies {
    compileOnly(libs.paper.api)
    compileOnly("io.netty:netty-transport:4.2.16.Final") // the server's own netty (smoke veil handler)
    compileOnly(libs.voicechat.api) // Simple Voice Chat (optional plugin): team voice groups
    compileOnly(libs.vosk) // offline speech recognition for voice moderation (downloaded by the server: plugin.yml libraries)
    implementation(project(":tactical-engine"))
    implementation(libs.hikari)
    implementation(libs.sqlite.jdbc)
}

tasks.processResources {
    val props = mapOf("version" to project.version)
    inputs.properties(props)
    filesMatching("plugin.yml") { expand(props) }
}

tasks.shadowJar {
    archiveBaseName.set("Tactical")
    archiveClassifier.set("")
    relocate("com.zaxxer.hikari", "dev.tactical.lib.hikari")
    // sqlite-jdbc loads native libs by package name; it is NOT relocated (documented in docs/BUILDING.md).
    exclude("META-INF/maven/**")
    mergeServiceFiles()
}

tasks.assemble { dependsOn(tasks.shadowJar) }
