package dev.keel.mc.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.keel.core.chunk.ChunkBatchDemand;
import dev.keel.netty.chunk.ChunkCache;
import dev.keel.netty.chunk.ChunkStats;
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
    @Unique private ChunkStats keel$batchStats;
    @Unique private long keel$batchPackets;
    @Unique private long keel$batchTransform;

    @Inject(method = "handleChunkBatchStart", at = @At("HEAD"))
    private void keel$startBatch(CallbackInfo ci) {
        keel$batchStart = System.nanoTime();
        var connection = ((ClientPacketListener) (Object) this).getConnection();
        var channel = ((ConnectionAccessor) connection).keel$channel();
        // An off-loop marker can arrive after Netty has already decoded the next batch.
        keel$batchStats = channel != null && channel.eventLoop().inEventLoop() ? ChunkCache.stats(channel) : null;
        if (keel$batchStats != null) {
            keel$batchPackets = keel$batchStats.packets();
            keel$batchTransform = keel$batchStats.transformNanos();
        }
    }

    @ModifyExpressionValue(method = "handleChunkBatchFinished", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/multiplayer/ChunkBatchSizeCalculator;getDesiredChunksPerTick()F"))
    private float keel$request(float vanilla, ClientboundChunkBatchFinishedPacket packet) {
        long start = keel$batchStart;
        keel$batchStart = 0;
        var connection = ((ClientPacketListener) (Object) this).getConnection();
        var channel = ((ConnectionAccessor) connection).keel$channel();
        var stats = channel == null ? null : ChunkCache.stats(channel);
        boolean measured = stats != null && stats == keel$batchStats && channel.eventLoop().inEventLoop()
                && stats.packets() - keel$batchPackets == packet.batchSize();
        boolean revisit = measured && stats.allSessionHits(keel$batchPackets, packet.batchSize());
        long restore = measured ? stats.transformNanos() - keel$batchTransform : 0;
        keel$batchStats = null;
        long elapsed = start == 0 || stats == null ? 0 : System.nanoTime() - start;
        return keel$demand.update(vanilla, packet.batchSize(), elapsed, revisit, restore);
    }
}
