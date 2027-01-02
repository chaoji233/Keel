package keel

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.File

fun mixinConfig(template: File, game: Game, loader: String, java: Int): String {
    val config = (JsonSlurper().parse(template, "UTF-8") as Map<*, *>).toMutableMap()
    config["compatibilityLevel"] = "JAVA_$java"
    if (game.platform(loader) == "forge" && game.fml != null && (game.shadeExtras || game.fml in 49..59)) {
        config["plugin"] = "dev.keel.mc.mixin.MixinExtrasPlugin"
    }
    val common = config["mixins"] as List<*>
    config["mixins"] = buildList {
        if (game.api.chunkBatches) {
            add("ChunkMapMixin")
            add("PlayerChunkSenderMixin")
        } else add("TrackingOrderMixin")
        if (game.fabricLogin(loader)) add("FabricLoginMixin")
        val client = buildList {
            addAll(config["client"] as List<*>)
            add("LocalSettingsMixin")
            if (game.api.chunkBatches) add("ChunkBatchMixin")
        }
        if (!game.payloadRegistry(loader)) {
            if (game.api.configuration) add("ConfigCodecMixin")
            add("ConfigServerMixin")
            config["client"] = client + "ConfigClientMixin"
        } else config["client"] = client
        addAll(common)
    }
    return JsonOutput.prettyPrint(JsonOutput.toJson(config))
}

fun resourcePack(format: Int): String {
    val pack = mutableMapOf<String, Any>("description" to "Keel translations")
    if (format < 82) {
        pack["pack_format"] = format
        if (format >= 65) pack["supported_formats"] = listOf(format, format)
    } else {
        pack["min_format"] = format
        pack["max_format"] = format
    }
    return JsonOutput.prettyPrint(JsonOutput.toJson(mapOf("pack" to pack)))
}
