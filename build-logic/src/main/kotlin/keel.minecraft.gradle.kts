import groovy.json.JsonOutput
import keel.gameFor
import keel.mixinConfig
import keel.resourcePack
import keel.verifyModJar

// Shared packaging for Stonecutter projects named <minecraft>-<loader>.
plugins {
    java
}

val target = project.name
val loader = target.substringAfterLast('-')
val game = gameFor(target)
val trackingOrder = game.controller == "modern" && !game.api.chunkBatches
val platform = game.platform(loader)
val loaderSources = project.parent!!.layout.projectDirectory.dir("src/$platform")
val modId = property("mod.id").toString()
val modVersion = property("mod.version").toString()
val javaVersion = game.java
// Forge's Mixin 0.8.5 and 0.8.7 do not define JAVA_21 and JAVA_25 respectively.
val mixinJava = when {
    platform != "forge" || game.fml == null -> javaVersion
    game.fml <= 50 -> minOf(javaVersion, 17)
    else -> 21
}
val netty40 = game.netty40

group = property("mod.group").toString()
version = "$modVersion+$target"
base.archivesName = modId

// Stonecutter supplies src/main. Only add the selected loader's entrypoint and resources.
sourceSets.main {
    java.srcDir(loaderSources.dir("java"))
    if (game.controller == "modern") {
        if (game.payloadRegistry(loader)) {
            java.exclude("**/Config*Mixin.java")
        } else java.exclude("**/NeoConfigNetwork.java")
        if (!game.api.configuration) java.exclude("**/ConfigCodecMixin.java")
    }
    if (platform != "fabric") java.exclude("**/ClientLanguageMixin.java")
    if (!game.fabricLogin(loader)) java.exclude("**/FabricLoginMixin.java", "**/LoginGate.java")
    if (game.api.packetTypes) java.exclude("**/LegacyPacketNames.java")
    if (trackingOrder) {
        java.exclude("**/PlayerChunkSenderMixin.java", "**/ChunkMapMixin.java", "**/ChunkBatchMixin.java")
    } else if (game.controller == "modern") java.exclude("**/TrackingOrderMixin.java")
    resources.srcDir(loaderSources.dir("resources"))
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(maxOf(javaVersion, 21))
    sourceCompatibility = JavaVersion.toVersion(javaVersion)
    targetCompatibility = JavaVersion.toVersion(javaVersion)
}

tasks.withType<JavaCompile>().configureEach {
    options.release = mixinJava
    options.encoding = "UTF-8"
}

val metadata = mutableMapOf(
    "id" to modId,
    "name" to property("mod.name"),
    "author" to property("mod.author"),
    "version" to version.toString(),
    "modVersion" to modVersion,
    "description" to property("mod.description"),
    "license" to property("mod.license"),
    "sources" to property("mod.sources"),
    "minecraft" to property("deps.minecraft_range"),
    "loader" to property("deps.loader_range"),
    "java" to javaVersion,
)

game.fml?.let { metadata["fml"] = it }
if (platform == "neoforge") {
    val major = (findProperty("deps.fml") as? String)?.substringBefore('.') ?: "4"
    metadata["neoFml"] = major
    metadata["neoRequired"] = if (major == "1") "mandatory=true" else "type=\"required\""
}

if (game.controller == "modern") {
    val template = project.parent!!.layout.projectDirectory.file("src/main/templates/keel.mixins.json")
    val generateMetadata = tasks.register("generateModMetadata") {
        val output = layout.buildDirectory.dir("generated/modMetadata")
        val pack = if (platform == "fabric") null else resourcePack(requireNotNull(game.packFormat))
        val mixins = mixinConfig(template.asFile, game, loader, mixinJava)
        inputs.property("mixins", mixins)
        inputs.property("pack", pack.orEmpty())
        outputs.dir(output)
        doLast {
            val dir = output.get().asFile
            dir.mkdirs()
            dir.resolve("keel.mixins.json").writeText(mixins)
            if (pack != null) dir.resolve("pack.mcmeta").writeText(pack)
        }
    }
    tasks.processResources { from(generateMetadata) }
}

tasks.processResources {
    if (platform == "fabric" || game.launchWrapper) {
        from(rootProject.tasks.named("generateModIcon")) { into("assets/$modId") }
    } else {
        // Catalogue only accepts filenames at the root of the mod JAR.
        from(rootProject.tasks.named("generateModIcon")) { rename { "keel-icon.png" } }
        from(rootProject.file("platform/catalogue")) { include("keel-logo.png", "keel-banner.png") }
    }
    if (loader == "fabric") from(rootProject.tasks.named("generateHudLabels")) { into("dev/keel/hud") }
    inputs.properties(metadata)
    filesMatching(listOf("fabric.mod.json", "mcmod.info", "keel.fabric.mixins.json", "keel.neoforge.mixins.json")) {
        // These placeholders are inside JSON strings, including URLs and version ranges.
        expand(metadata.mapValues { JsonOutput.toJson(it.value.toString()).removeSurrounding("\"") })
    }
    filesMatching(listOf("META-INF/neoforge.mods.toml", "META-INF/mods.toml")) {
        expand(metadata)
    }
    if (platform == "neoforge" && !game.api.neoForgeToml) rename("neoforge.mods.toml", "mods.toml")
}

// Only Keel's own modules belong in the mod jar. Minecraft provides Netty.
val bundled = configurations.register("bundled") { isTransitive = false }

if (game.controller == "modern") {
    val libs = versionCatalogs.named("libs")
    dependencies {
        testImplementation(platform(libs.findLibrary("junit-bom").get()))
        testImplementation(libs.findLibrary("junit-jupiter").get())
        testImplementation(libs.findLibrary("asm-tree").get())
        testRuntimeOnly(libs.findLibrary("junit-launcher").get())
    }
    tasks.test { useJUnitPlatform() }
}

dependencies {
    if (netty40) {
        implementation(project(":java:core"))
        implementation(project(path = ":java:netty", configuration = "netty40Elements"))
        bundled(project(path = ":java:netty", configuration = "netty40Elements"))
    } else {
        implementation(project(":java:netty"))
        bundled(project(":java:netty"))
    }
    bundled(project(path = ":java:core", configuration = "shadowRuntimeElements"))
}

tasks.jar {
    from(bundled.flatMap { it.elements }.map { files -> files.map { zipTree(it) } }) {
        exclude("META-INF/MANIFEST.MF")
    }
    from(rootProject.file("LICENSE")) { rename { "LICENSE_$modId" } }
    from(rootProject.file("NOTICE")) { rename { "NOTICE_$modId" } }
}

// Loom and SRG remapping can change the final archive after the jar task.
val verifyArchive = tasks.register("verifyModJar") {
    group = "verification"
    description = "Checks the Minecraft requirement and mixins in the production mod JAR."
    dependsOn(tasks.assemble)
    val archive = layout.buildDirectory.file("libs/$modId-${project.version}.jar")
    inputs.file(archive)
    doLast { verifyModJar(archive.get().asFile, game, loader) }
}
tasks.check { dependsOn(verifyArchive) }
