package dev.keel.legacy.mixin;

import dev.keel.legacy.LegacyNetwork;
import dev.keel.netty.KeelSession;
import dev.keel.netty.TcpLogin;
import io.netty.channel.Channel;
import io.netty.channel.local.LocalChannel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.CompletableFuture;

//? if fabric {
/*@Mixin(targets = "net.minecraft.class_3248", remap = false)
*///?} else {
@Mixin(targets = "net.minecraft.network.login.ServerLoginNetHandler", remap = false)
//?}
abstract class LoginMixin {
    @Unique private Channel keel$channel;
    @Unique private CompletableFuture<Void> keel$query;

    @Inject(method = {"func_147326_c", "method_14384"}, at = @At("HEAD"), cancellable = true)
    private void keel$negotiate(CallbackInfo ci) {
        if (keel$channel == null) keel$channel = LegacyNetwork.loginChannel(this);
        if (keel$query == null) {
            dev.keel.core.config.KeelConfig config = LegacyNetwork.settings();
            if (keel$channel instanceof LocalChannel || !TcpLogin.enabled(keel$channel, config)) return;
            keel$query = TcpLogin.query(keel$channel, config);
        }
        if (!keel$query.isDone()) ci.cancel();
    }

    // The second guard in the compression branch checks for a local connection.
    // Keep all other local-connection checks, including authentication, untouched.
    @Redirect(method = {"func_147326_c", "method_14384"}, at = @At(value = "INVOKE", ordinal = 0,
            //? if fabric {
            /*target = "Lnet/minecraft/class_2535;method_10756()Z"))
            *///?} else {
            target = "Lnet/minecraft/network/NetworkManager;func_150731_c()Z"))
            //?}
    private boolean keel$skipZlib(@Coerce Object manager) {
        return keel$channel instanceof LocalChannel || KeelSession.active(keel$channel);
    }
}
