package dev.keel.mc.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.keel.core.chunk.ChunkMotion;
import dev.keel.core.chunk.BatchFeedback;
import dev.keel.core.chunk.ChunkPacer;
import dev.keel.core.chunk.ChunkPriority;
import dev.keel.core.chunk.FlightDeferral;
import dev.keel.core.chunk.TcpChunkPacer;
import dev.keel.mc.KeelMod;
import dev.keel.mc.chunk.TerrainSource;
import dev.keel.mc.chunk.TrackedSender;
import dev.keel.netty.ConnectionMetrics;
import dev.keel.netty.KeelSession;
import dev.keel.netty.QuicChannel;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Comparator;
import java.util.List;
import java.util.stream.LongStream;
import java.util.stream.Stream;

/** Rank pending Keel chunks and pace batches against the active transport. */
@Mixin(PlayerChunkSender.class)
abstract class PlayerChunkSenderMixin implements TrackedSender {
    @Shadow @Final private LongSet pendingChunks;
    @Shadow private int unacknowledgedBatches;
    @Unique private ChunkPacer keel$pacer;
    @Unique private int keel$queueMillis;
    @Unique private int keel$limit;
    @Unique private int keel$tick;
    @Unique private long keel$cursor;
    @Unique private final ChunkMotion keel$motion = new ChunkMotion();
    @Unique private ChunkPriority keel$priority;
    @Unique private FlightDeferral keel$flight;
    @Unique private FlightDeferral.View keel$view;
    @Unique private int keel$batches;
    @Unique private TcpChunkPacer keel$tcp;
    @Unique private BatchFeedback keel$feedback;

    @Override public void keel$track(BatchFeedback feedback) {
        keel$feedback = feedback;
    }

    @ModifyExpressionValue(method = "markChunkPendingToSend", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/LongSet;add(J)Z", remap = false))
    private boolean keel$ready(boolean added, LevelChunk chunk) {
        if (added && (keel$flight != null || keel$feedback != null)) {
            //? if recordpos {
            /*long pos = chunk.getPos().pack();
            *///?} else {
            long pos = chunk.getPos().toLong();
            //?}
            if (keel$flight != null) keel$flight.ready(pos, chunk.getLevel().getServer().getTickCount());
            if (keel$feedback != null) keel$feedback.ready(pos, System.nanoTime());
        }
        return added;
    }

    @Inject(method = "sendNextChunks", at = @At("HEAD"), cancellable = true)
    private void keel$prepare(ServerPlayer player, CallbackInfo ci) {
        keel$priority = null;
        keel$view = null;
        if (!KeelMod.config().prioritizeChunks()) {
            keel$flight = null;
            return;
        }
        boolean flying = KeelMod.config().flightDeferral() && !player.onGround() && !player.isChangingDimension()
                && (player.isFallFlying() || player.getAbilities().flying);
        keel$motion.sample(player.tickCount, player.getX(), player.getY(), player.getZ(), flying);
        if (!keel$motion.canDefer()) {
            keel$flight = null;
        }
        if (pendingChunks.isEmpty() && keel$feedback != null) keel$feedback.idle();
        if (pendingChunks.isEmpty() && !keel$motion.canDefer()) {
            return;
        }
        var connection = ((ServerListenerAccessor) player.connection).keel$connection();
        var channel = ((ConnectionAccessor) connection).keel$channel();
        if (!KeelSession.active(channel)) {
            return;
        }
        // Start observing new arrivals even while the queue is empty or pacing is paused.
        if (keel$motion.canDefer() && keel$flight == null) {
            keel$flight = new FlightDeferral();
        }
        if (pendingChunks.isEmpty()) {
            return;
        }
        QuicChannel quic = channel instanceof QuicChannel q && !q.usingTcp() ? q : null;
        if (quic == null) keel$pacer = null;
        else keel$tcp = null;
        var stats = quic == null ? null : quic.quicStats();
        if (!channel.isWritable() || (stats != null && stats.recovering())) {
            ci.cancel();
            return;
        }
        var server = player.level().getServer();
        keel$tick = server.getTickCount();
        //? if ticknanos {
        long tickNanos = server.getAverageTickTimeNanos();
        //?} else {
        /*long tickNanos = (long) (server.getAverageTickTime() * 1_000_000.0);
        *///?}
        keel$cursor = quic == null ? 0 : quic.wireBytesSent();
        var metrics = ConnectionMetrics.of(channel);
        if (keel$feedback == null) {
            keel$feedback = metrics == null ? new BatchFeedback() : metrics.trackBatches();
        }
        int queueMillis = KeelMod.config().targetQueueMillis();
        if (queueMillis != keel$queueMillis) {
            keel$queueMillis = queueMillis;
            keel$tcp = null;
            keel$pacer = null;
        }
        boolean interacting = KeelMod.config().interactionAware() && metrics != null
                && metrics.interacting(KeelMod.config().interactionHoldMillis());
        if (quic == null) {
            long queryNanos = metrics == null ? 0 : metrics.tcpQueryNanos();
            if (keel$tcp == null) {
                keel$tcp = new TcpChunkPacer(queryNanos, queueMillis);
            }
            int limit = keel$tcp.limit(unacknowledgedBatches, interacting);
            keel$limit = keel$feedback.limitTcp(keel$tick, limit, pendingChunks.size(), tickNanos, queryNanos, interacting);
        } else {
            if (keel$pacer == null) {
                var pool = ((TerrainSource) server.getConnection()).keel$terrainPool();
                keel$pacer = new ChunkPacer(KeelMod.config().congestion(), pool, queueMillis);
            }
            int limit = stats == null ? Integer.MAX_VALUE : keel$pacer.limit(keel$tick, keel$cursor,
                    stats.rttMicros(), stats.minRttMicros(), stats.congestionWindow(), unacknowledgedBatches,
                    interacting, stats.queuedBytes(), stats.udpBytesSent(), tickNanos, keel$motion.canDefer());
            keel$limit = keel$feedback.limit(keel$tick, limit, pendingChunks.size(), tickNanos,
                    stats == null ? 0 : keel$pacer.feedbackBaseMicros(), interacting);
            quic.setBandwidthLimited(stats != null && keel$pacer.bandwidthLimited()
                    && keel$feedback.allowExpensiveCompression() && !interacting);
        }
        if (keel$limit == 0) {
            ci.cancel();
            return;
        }
        var center = player.chunkPosition();
        if (keel$flight != null && player.getChunkTrackingView() instanceof ChunkTrackingView.Positioned tracking
                && center.equals(tracking.center())) {
            keel$view = tracking::contains;
        }
        var view = player.getLookAngle();
        //? if recordpos {
        /*keel$priority = keel$motion.priority(center.x(), center.z(), view.x, view.z,
        *///?} else {
        keel$priority = keel$motion.priority(center.x, center.z, view.x, view.z,
        //?}
                stats == null ? 0 : stats.rttMicros(), keel$feedback.ackMicros(), pendingChunks.size());
    }

    // Filter before least() on constrained batches and before chunk lookup on full batches.
    @ModifyExpressionValue(method = "collectChunksToSend", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/LongSet;stream()Ljava/util/stream/Stream;", remap = false))
    private Stream<Long> keel$candidates(Stream<Long> pending) {
        return keel$view == null ? pending : pending.filter(this::keel$eligible);
    }

    @ModifyExpressionValue(method = "collectChunksToSend", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/LongSet;longStream()Ljava/util/stream/LongStream;", remap = false))
    private LongStream keel$allCandidates(LongStream pending) {
        return keel$view == null ? pending : pending.filter(this::keel$eligible);
    }

    @Unique
    private boolean keel$eligible(long pos) {
        return !keel$flight.recent(pos, keel$tick)
                || !keel$priority.expires(ChunkPos.getX(pos), ChunkPos.getZ(pos), keel$view);
    }

    @ModifyArg(method = "collectChunksToSend", index = 0,
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Mth;floor(F)I"))
    private float keel$cap(float quota) {
        return keel$priority == null ? quota : Math.min(quota, keel$limit);
    }

    @Inject(method = "collectChunksToSend", at = @At("RETURN"))
    private void keel$sample(CallbackInfoReturnable<List<LevelChunk>> result) {
        if (keel$priority != null && !result.getReturnValue().isEmpty()) {
            long now = System.nanoTime();
            keel$feedback.sent(now);
            for (var chunk : result.getReturnValue()) {
                //? if recordpos {
                /*keel$feedback.selected(chunk.getPos().pack(), now);
                *///?} else {
                keel$feedback.selected(chunk.getPos().toLong(), now);
                //?}
            }
        }
        if (keel$priority != null && keel$pacer != null) {
            keel$pacer.sent(keel$tick, keel$cursor, result.getReturnValue().size());
        } else if (keel$priority != null && keel$tcp != null && !result.getReturnValue().isEmpty()) {
            keel$tcp.sent(System.nanoTime(), unacknowledgedBatches);
        }
    }

    @Inject(method = "onChunkBatchReceivedByClient", at = @At("HEAD"))
    private void keel$tcpAck(float requested, CallbackInfo ci) {
        if (keel$feedback != null) keel$feedback.acknowledged(System.nanoTime(), requested);
        if (keel$tcp != null) keel$tcp.acknowledged(System.nanoTime());
    }

    @ModifyArg(method = "collectChunksToSend", index = 1,
            at = @At(value = "INVOKE", target = "Lcom/google/common/collect/Comparators;least(ILjava/util/Comparator;)Ljava/util/stream/Collector;", remap = false))
    private Comparator<Long> keel$select(Comparator<Long> original) {
        var priority = keel$priority;
        // Periodically give the nearest off-screen chunks the vanilla opportunity.
        if (priority == null || ++keel$batches % 8 == 0) {
            return original;
        }
        return Comparator.comparingDouble(pos -> priority.score(ChunkPos.getX(pos), ChunkPos.getZ(pos)));
    }

    @ModifyArg(method = "collectChunksToSend", index = 0,
            at = @At(value = "INVOKE", target = "Ljava/util/stream/Stream;sorted(Ljava/util/Comparator;)Ljava/util/stream/Stream;", remap = false))
    private Comparator<LevelChunk> keel$order(Comparator<LevelChunk> original) {
        var priority = keel$priority;
        return priority == null ? original : Comparator.comparingDouble(chunk ->
                //? if recordpos {
                /*priority.score(chunk.getPos().x(), chunk.getPos().z()));
                *///?} else {
                priority.score(chunk.getPos().x, chunk.getPos().z));
                //?}
    }
}
