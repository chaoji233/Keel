package keel

import com.electronwill.nightconfig.core.UnmodifiableConfig
import com.electronwill.nightconfig.toml.TomlParser
import groovy.json.JsonSlurper
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AnnotationNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InvokeDynamicInsnNode
import java.io.File
import java.util.jar.JarFile

/** Verify the loader-facing metadata after resource expansion and production remapping. */
fun verifyModJar(file: File, game: Game, loader: String) = JarFile(file).use { jar ->
    fun read(path: String): String {
        val entry = checkNotNull(jar.getEntry(path)) { "Missing $path in $file" }
        return jar.getInputStream(entry).bufferedReader().use { it.readText() }
    }
    fun json(path: String) = JsonSlurper().parseText(read(path)) as Map<*, *>
    fun hasClass(name: String) = jar.getEntry(name.replace('.', '/') + ".class") != null
    fun bytecode(name: String): ClassNode {
        val entry = jar.getJarEntry(name.replace('.', '/') + ".class")
        return jar.getInputStream(entry).use {
            val node = ClassNode()
            ClassReader(it).accept(node, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
            node
        }
    }
    fun expectVersion(actual: Any?, expected: String) {
        check(actual == expected) { "$file declares Minecraft '$actual', expected '$expected'" }
    }

    val modern = game.controller == "modern"
    val platform = game.platform(loader)
    val screen = if (modern) "dev.keel.mc.client.ConfigScreen" else "dev.keel.legacy.LegacyConfigScreen"
    for (type in listOf(screen, "dev.keel.core.config.ConfigEditor", "dev.keel.netty.ConfigCodec")) {
        check(hasClass(type)) { "Missing settings editor class $type in $file" }
    }
    if (modern && platform == "forge" && game.mcp != null) {
        // Named development tests cannot exercise SRG lambda linkage in a production jar.
        val callbacks = bytecode(screen).methods.flatMap { it.instructions.toArray().toList() }
            .filterIsInstance<InvokeDynamicInsnNode>()
            .filter { it.bsm.owner == "java/lang/invoke/LambdaMetafactory" }
            .filter { Type.getReturnType(it.desc).className.startsWith("net.minecraft.client.gui.components.") }
        check(callbacks.isNotEmpty()) { "Missing settings button callbacks in $file" }
        for (callback in callbacks) {
            check(callback.name.matches(Regex("m_[0-9]+_"))) {
                "Unmapped settings callback ${callback.name}${callback.desc} in $file"
            }
        }
    }
    check(jar.entries().asSequence().none { it.name.startsWith("net/minecraft/") || it.name.startsWith("com/mojang/") }) {
        "Game descriptors leaked into $file"
    }
    if (modern && platform != "fabric") {
        val pack = json("pack.mcmeta")["pack"] as Map<*, *>
        val expected = requireNotNull(game.packFormat)
        if (expected < 82) {
            check(pack["pack_format"] == expected) { "Incorrect resource pack format in $file" }
            if (expected >= 65) check(pack["supported_formats"] == listOf(expected, expected)) {
                "Incorrect supported resource pack formats in $file"
            }
        } else check(pack["min_format"] == expected && pack["max_format"] == expected) {
            "Incorrect resource pack format range in $file"
        }
    }
    val configs = when {
        game.launchWrapper -> {
            val info = JsonSlurper().parseText(read("mcmod.info")) as List<*>
            expectVersion((info.single() as Map<*, *>)["mcversion"], game.minecraft)
            val plugin = jar.manifest.mainAttributes.getValue("FMLCorePlugin")
            check(plugin != null && hasClass(plugin)) { "Missing FML core plugin in $file" }
            return@use
        }
        platform == "fabric" -> {
            val metadata = json("fabric.mod.json")
            expectVersion((metadata["depends"] as Map<*, *>)["minecraft"], game.minecraft)
            metadata["mixins"] as List<*>
        }
        else -> {
            val neo = platform == "neoforge"
            val path = if (neo && game.api.neoForgeToml) "META-INF/neoforge.mods.toml" else "META-INF/mods.toml"
            val toml = TomlParser().parse(read(path))
            val mod = toml.get<List<UnmodifiableConfig>>("mods").single { it.get<String>("modId") == "keel" }
            fun asset(name: String, expected: String?) {
                check(expected == name && jar.getEntry(name) != null) { "Missing or incorrect $name in $file" }
            }
            asset("keel-logo.png", mod.get("logoFile"))
            asset("keel-icon.png", toml.get("modproperties.keel.catalogueImageIcon"))
            asset("keel-banner.png", toml.get("modproperties.keel.catalogueBackground"))
            jar.getInputStream(jar.getEntry("keel-banner.png")).use {
                val image = javax.imageio.ImageIO.read(it)
                check(image.width == 512 && image.height == 256) { "Invalid Catalogue banner size in $file" }
            }
            val minecraft = toml.get<List<UnmodifiableConfig>>("dependencies.keel")
                .single { it.get<String>("modId") == "minecraft" }
            expectVersion(minecraft.get<String>("versionRange"), "[${game.minecraft}]")
            if (neo) toml.get<List<UnmodifiableConfig>>("mixins").map { it.get<String>("config") }
            else listOf(jar.manifest.mainAttributes.getValue("MixinConfigs"))
        }
    }
    val expected = if (!modern) listOf("keel.legacy.mixins.json") else buildList {
        add("keel.mixins.json")
        if (platform != "forge") add("keel.$platform.mixins.json")
    }
    check(configs.toSet() == expected.toSet()) { "Expected $expected in $file, found $configs" }
    for (path in expected) {
        val config = json(path)
        val mixins = listOf("mixins", "server", "client").flatMap { config[it] as? List<*> ?: emptyList<Any>() }
        for (name in mixins) {
            val type = "${config["package"]}.$name"
            check(hasClass(type)) { "Missing $type referenced by $path in $file" }
            if (platform == "neoforge" && game.minecraft == "26.1.2") {
                // The oldest supported loader bundles MixinExtras 0.5.4, which casts @At to AnnotationNode.
                for (method in bytecode(type).methods) {
                    val redirect = method.visibleAnnotations.orEmpty().find { it.desc.endsWith("/Redirect;") } ?: continue
                    val at = redirect.values.chunked(2).single { it.first() == "at" }.last()
                    check(at is AnnotationNode) { "Incompatible @Redirect.at on $type.${method.name} in $file" }
                }
            }
        }
        if (path == "keel.mixins.json") {
            val needsPlugin = platform == "forge" && game.fml != null && (game.shadeExtras || game.fml in 49..59)
            if (platform == "forge" && game.shadeExtras) {
                check(hasClass("dev.keel.internal.mixinextras.MixinExtrasBootstrap")
                        && !hasClass("com.llamalad7.mixinextras.MixinExtrasBootstrap")
                        && jar.getEntry("LICENSE_MixinExtras") != null
                        && jar.getEntry("META-INF/jarjar/metadata.json") == null) {
                    "Invalid relocated MixinExtras in $file"
                }
            }
            val plugin = config["plugin"]
            check(if (needsPlugin) plugin == "dev.keel.mc.mixin.MixinExtrasPlugin" && hasClass(plugin as String)
                  else plugin == null) { "Incorrect MixinExtras bootstrap in $file" }
            for (name in listOf("PlayerChunkSenderMixin", "ChunkMapMixin", "ChunkBatchMixin", "TrackingOrderMixin")) {
                val enabled = if (name == "TrackingOrderMixin") !game.api.chunkBatches else game.api.chunkBatches
                check((name in mixins) == enabled) { "Incorrect $name selection in $file" }
            }
            check(hasClass("dev.keel.mc.metrics.LegacyPacketNames") == !game.api.packetTypes) {
                "Incorrect packet name lookup in $file"
            }
            val registry = game.payloadRegistry(loader)
            check(hasClass("dev.keel.mc.config.NeoConfigNetwork") == registry &&
                "LocalSettingsMixin" in mixins && ("ConfigServerMixin" in mixins) == !registry &&
                ("ConfigClientMixin" in mixins) == !registry &&
                ("ConfigCodecMixin" in mixins) == (!registry && game.api.configuration)) {
                "Incorrect settings transport in $file"
            }
            check(("FabricLoginMixin" in mixins) == game.fabricLogin(loader)) { "Incorrect login mixin in $file" }
        }
    }
}
