import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    kotlin("jvm") version "2.4.10"
    id("fabric-loom") version "1.18.0-alpha.19"
}

version = property("mod_version") as String
group = property("maven_group") as String
base.archivesName.set(property("archives_base_name") as String)

val javaVersion = 21

java {
    toolchain.languageVersion = JavaLanguageVersion.of(javaVersion)
    withSourcesJar()
}

repositories {
    // SGUI: server-side chest menus that work on vanilla clients
    maven("https://maven.nucleoid.xyz") { name = "Nucleoid" }
    mavenCentral()
}

dependencies {
    minecraft("com.mojang:minecraft:${property("minecraft_version")}")
    mappings("net.fabricmc:yarn:${property("yarn_mappings")}:v2")
    modImplementation("net.fabricmc:fabric-loader:${property("loader_version")}")
    modImplementation("net.fabricmc:fabric-language-kotlin:${property("kotlin_loader_version")}")
    modImplementation("net.fabricmc.fabric-api:fabric-api:${property("fabric_version")}")
    // Bundled inside the jar, so servers don't have to install it
    modImplementation(include("eu.pb4:sgui:${property("sgui_version")}")!!)
    // Permission nodes (LuckPerms and other permission mods); bundled as well
    modImplementation(include("me.lucko:fabric-permissions-api:${property("permissions_api_version")}")!!)

    testImplementation("net.fabricmc:fabric-loader-junit:${property("loader_version")}")
}

tasks.test {
    useJUnitPlatform()
}

tasks.processResources {
    val props = mapOf(
        "version" to project.version,
        "minecraft_version" to project.property("minecraft_version"),
        "loader_version" to project.property("loader_version"),
        "kotlin_loader_version" to project.property("kotlin_loader_version"),
    )
    inputs.properties(props)
    filteringCharset = "UTF-8"
    filesMatching("fabric.mod.json") { expand(props) }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(javaVersion)
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions.jvmTarget.set(JvmTarget.fromTarget(javaVersion.toString()))
}

tasks.jar {
    from("LICENSE.txt") { rename { "LICENSE_${base.archivesName.get()}.txt" } }
}
