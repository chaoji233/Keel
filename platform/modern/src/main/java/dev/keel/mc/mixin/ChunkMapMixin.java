package dev.keel.mc.mixin;

//? if >=1.21 && <1.21.2 {
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
//?}
import dev.keel.mc.KeelMod;
import dev.keel.mc.chunk.TrackedSender;
import dev.keel.netty.ConnectionMetrics;
import dev.keel.netty.KeelSession;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
//? if >=1.21 && <1.21.2 {
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.Slice;
//?}
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BooleanSupplier;

/** Observe new tracking requests before the readiness lookup. */
@Mixin(ChunkMap.class)
abstract class ChunkMapMixin {
    //? if >=1.21 && <1.21.2 {
    // In 1.21 and 1.21.1 an already completed save future can requeue its
    // unload immediately while generation still holds the chunk. Give each
    // queued callback one turn before letting the next server tick run.
    @Unique private int keel$trackingTicks;
    @Unique private BooleanSupplier keel$tickTime;
    @Unique private int keel$remaining = -1;

    @Inject(method = "tick(Ljava/util/function/BooleanSupplier;)V", at = @At("HEAD"))
    private void keel$beginTick(BooleanSupplier time, CallbackInfo ci) {
        if (keel$trackingTicks > 0) {
            keel$trackingTicks--;
            if (KeelMod.config().prioritizeChunks()) keel$tickTime = time;
        }
    }

    @Inject(method = "tick(Ljava/util/function/BooleanSupplier;)V", at = @At("RETURN"))
    private void keel$endTick(BooleanSupplier time, CallbackInfo ci) {
        keel$tickTime = null;
        keel$remaining = -1;
    }

    @ModifyExpressionValue(method = "processUnloads", require = 0, expect = 0,
            at = @At(value = "INVOKE", target = "Ljava/util/Queue;size()I", remap = false))
    private int keel$unloadCount(int size, BooleanSupplier time) {
        keel$remaining = time == keel$tickTime ? size : -1;
        return size;
    }

    // Only the optional queue drain uses this check. Leave vanilla's mandatory
    // backlog work, subsequent save checks and explicit save-all passes alone.
    @ModifyExpressionValue(method = "processUnloads", require = 0, expect = 0,
            slice = @Slice(from = @At(value = "INVOKE", target = "Ljava/util/Queue;size()I", remap = false),
                    to = @At(value = "INVOKE", target = "Ljava/util/Queue;poll()Ljava/lang/Object;", remap = false)),
            at = @At(value = "INVOKE", target = "Ljava/util/function/BooleanSupplier;getAsBoolean()Z", remap = false))
    private boolean keel$allowUnload(boolean timeLeft) {
        if (keel$remaining < 0) return timeLeft;
        if (keel$remaining == 0) return false;
        keel$remaining--;
        return timeLeft;
    }
    //?}

    @Inject(method = "markChunkPendingToSend(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/level/ChunkPos;)V",
            at = @At("HEAD"))
    private void keel$requested(ServerPlayer player, ChunkPos pos, CallbackInfo ci) {
        if (!KeelMod.config().prioritizeChunks()) return;
        var connection = ((ServerListenerAccessor) player.connection).keel$connection();
        var channel = ((ConnectionAccessor) connection).keel$channel();
        if (!KeelSession.active(channel)) return;
        //? if >=1.21 && <1.21.2 {
        keel$trackingTicks = 40;
        //?}
        var metrics = ConnectionMetrics.of(channel);
        if (metrics == null) return;
        var feedback = metrics.trackBatches();
        ((TrackedSender) player.connection.chunkSender).keel$track(feedback);
        //? if recordpos {
        /*feedback.requested(pos.pack(), System.nanoTime());
        *///?} else {
        feedback.requested(pos.toLong(), System.nanoTime());
        //?}
    }
}
