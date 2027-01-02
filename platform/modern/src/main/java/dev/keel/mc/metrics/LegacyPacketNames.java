package dev.keel.mc.metrics;

import net.minecraft.network.protocol.Packet;
//? if configuration {
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
//?}
import net.minecraft.network.protocol.game.*;
import net.minecraft.network.protocol.login.ClientboundGameProfilePacket;

/** Before PacketType, use class literals so names survive both production remappers. */
final class LegacyPacketNames {
    private LegacyPacketNames() {}

    private static final ClassValue<String> NAMES = new ClassValue<>() {
        @Override protected String computeValue(Class<?> type) {
            // The HUD starts accounting for vanilla zlib at login success.
            if (type == ClientboundGameProfilePacket.class) return "game_profile";
            if (type == ClientboundLoginPacket.class) return "login";
            //? if configuration {
            if (type == ClientboundChunkBatchStartPacket.class) return "chunk_batch_start";
            if (type == ClientboundChunkBatchFinishedPacket.class) return "chunk_batch_finished";
            //?}
            if (type == ClientboundPlayerPositionPacket.class) return "player_position";
            if (type == ClientboundSetHealthPacket.class) return "set_health";
            if (type == ClientboundSetScorePacket.class) return "set_score";
            //? if >=1.19.4 {
            if (type == net.minecraft.network.protocol.BundleDelimiterPacket.class) return "bundle_delimiter";
            if (type == ClientboundDamageEventPacket.class) return "damage_event";
            if (type == ClientboundHurtAnimationPacket.class) return "hurt_animation";
            //?}
            //? if <1.18 {
            /*if (type == ClientboundLevelChunkPacket.class) return "level_chunk_with_light";
            *///?} else {
            if (type == ClientboundLevelChunkWithLightPacket.class) return "level_chunk_with_light";
            //?}
            if (type == ClientboundLightUpdatePacket.class) return "light_update";
            if (type == ClientboundBlockEntityDataPacket.class) return "block_entity_data";
            if (type == ClientboundBlockUpdatePacket.class) return "block_update";
            if (type == ClientboundSectionBlocksUpdatePacket.class) return "section_blocks_update";
            if (type == ClientboundCustomPayloadPacket.class || type == ServerboundCustomPayloadPacket.class) return "custom_payload";
            if (type == ClientboundMoveEntityPacket.Pos.class) return "move_entity_pos";
            if (type == ClientboundMoveEntityPacket.PosRot.class) return "move_entity_pos_rot";
            if (type == ClientboundMoveEntityPacket.Rot.class) return "move_entity_rot";
            if (type == ClientboundSetEntityMotionPacket.class) return "set_entity_motion";
            if (type == ClientboundRotateHeadPacket.class) return "rotate_head";
            if (type == ClientboundTeleportEntityPacket.class) return "teleport_entity";
            if (type == ClientboundSetEntityDataPacket.class) return "set_entity_data";
            if (type == ServerboundInteractPacket.class) return "interact";
            if (type == ServerboundPlayerActionPacket.class) return "player_action";
            if (type == ServerboundContainerClickPacket.class) return "container_click";
            if (type == ServerboundUseItemPacket.class) return "use_item";
            if (type == ServerboundUseItemOnPacket.class) return "use_item_on";
            return type.getSimpleName();
        }
    };

    static String of(Packet<?> packet) {
        return NAMES.get(packet.getClass());
    }
}
