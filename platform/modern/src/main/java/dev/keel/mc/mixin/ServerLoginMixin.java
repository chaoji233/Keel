package dev.keel.mc.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.keel.mc.KeelMod;
import dev.keel.netty.KeelSession;
import dev.keel.netty.TcpLogin;
import net.minecraft.network.Connection;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.CompletableFuture;

/** Suppress the vanilla compression packet and its zlib setup callback together. */
@Mixin(ServerLoginPacketListenerImpl.class)
abstract class ServerLoginMixin
        //? if fabriclogin {
        implements dev.keel.mc.fabric.LoginGate
        //?}
{

    @Shadow @Final Connection connection;
    @Unique private CompletableFuture<Void> keel$query;

    //? if !configuration {
    /*@Inject(method = "handleAcceptedLogin", at = @At("HEAD"), cancellable = true)
    *///?} else {
    @Inject(method = "verifyLoginAndFinishConnectionSetup", at = @At("HEAD"), cancellable = true)
    //?}
    private void keel$negotiate(CallbackInfo ci) {
        if (!keel$loginReady()) ci.cancel();
    }

    // The Fabric login addon and vanilla verification must share the same answer,
    // including a decline. Otherwise a second query could follow the zlib threshold.
    @Unique
    public boolean keel$loginReady() {
        var channel = ((ConnectionAccessor) connection).keel$channel();
        if (keel$query != null) return keel$query.isDone();
        var config = KeelMod.config();
        if (connection.isMemoryConnection() || !TcpLogin.enabled(channel, config)) {
            keel$query = CompletableFuture.completedFuture(null);
            return true;
        }
        keel$query = TcpLogin.query(channel, config
                //? if neo_query_envelope {
                /*, true
                *///?}
        );
        return keel$query.isDone();
    }

    //? if loginoptions {
    /*// The setup packet and both login option transitions read this setting separately.
    @ModifyExpressionValue(method = {"verifyLoginAndFinishConnectionSetup", "loginFinishedPacketEnableOptions"},
            at = @At(value = "INVOKE", target = "Ljava/util/OptionalInt;isPresent()Z", remap = false), require = 2)
    private boolean keel$sendCompression(boolean enabled) {
        return enabled && !KeelSession.active(((ConnectionAccessor) connection).keel$channel());
    }
    *///?} else {
    //? if !configuration {
    /*@ModifyExpressionValue(method = "handleAcceptedLogin", at = @At(value = "INVOKE",
    *///?} else {
    @ModifyExpressionValue(method = "verifyLoginAndFinishConnectionSetup", at = @At(value = "INVOKE",
    //?}
            target = "Lnet/minecraft/server/MinecraftServer;getCompressionThreshold()I", ordinal = 0))
    private int keel$compressionThreshold(int threshold) {
        return KeelSession.active(((ConnectionAccessor) connection).keel$channel()) ? -1 : threshold;
    }
    //?}
}
