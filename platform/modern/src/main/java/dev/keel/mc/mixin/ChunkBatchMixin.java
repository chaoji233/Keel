package dev.keel.mc.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.keel.core.chunk.ChunkBatchDemand;
import dev.keel.netty.chunk.ChunkCache;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Measure the same receive interval as vanilla, including network waits and chunk restoration. */
@Mixin(ClientPacketListener.class)
abstract class ChunkBatchMixin {
    @Unique private final ChunkBatchDemand keel$demand = new ChunkBatchDemand();
    @Unique private long keel$batchStart;

    @Inject(method = "handleChunkBatchStart", at = @At("HEAD"))
    private void keel$startBatch(CallbackInfo ci) {
        keel$batchStart = System.nanoTime();
    }

    @ModifyExpressionValue(method = "handleChunkBatchFinished", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/multiplayer/ChunkBatchSizeCalculator;getDesiredChunksPerTick()F"))
    private float keel$request(float vanilla, ClientboundChunkBatchFinishedPacket packet) {
        long start = keel$batchStart;
        keel$batchStart = 0;
        var connection = ((ClientPacketListener) (Object) this).getConnection();
        var channel = ((ConnectionAccessor) connection).keel$channel();
        if (start == 0 || channel == null || ChunkCache.stats(channel) == null) return vanilla;
        return keel$demand.update(vanilla, packet.batchSize(), System.nanoTime() - start);
    }
}
