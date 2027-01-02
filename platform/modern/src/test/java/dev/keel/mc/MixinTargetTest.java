package dev.keel.mc;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Compare the compiled mixins with mapped game bytecode without initializing Minecraft. */
class MixinTargetTest {
    private static ClassNode read(String name) throws IOException {
        try (var input = MixinTargetTest.class.getResourceAsStream("/" + name + ".class")) {
            assertNotNull(input, name);
            var node = new ClassNode();
            new ClassReader(input).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return node;
        }
    }

    private static MethodNode hook(String mixin, String name) throws IOException {
        return read("dev/keel/mc/mixin/" + mixin).methods.stream()
                .filter(m -> m.name.equals(name)).findFirst().orElseThrow();
    }

    private static Object attribute(AnnotationNode annotation, String name) {
        var values = annotation.values;
        for (int i = 0; i < values.size(); i += 2) {
            if (values.get(i).equals(name)) return values.get(i + 1);
        }
        throw new AssertionError("Missing " + name + " on " + annotation.desc);
    }

    private static AnnotationNode injection(MethodNode hook) {
        return hook.visibleAnnotations.stream().filter(annotation -> annotation.desc.endsWith("/Inject;")
                || annotation.desc.endsWith("/ModifyExpressionValue;")).findFirst().orElseThrow();
    }

    private static String selector(MethodNode hook) {
        return (String) ((List<?>) attribute(injection(hook), "method")).get(0);
    }

    @Test
    void editorCallbacksTargetDeclaredGameMethods() throws IOException {
        checkEditorTarget("LocalSettingsMixin", "keel$localSettings");
        if (MixinTargetTest.class.getResource("/dev/keel/mc/config/NeoConfigNetwork.class") == null) {
            checkEditorTarget("ConfigClientMixin", "keel$config");
            checkEditorTarget("ConfigServerMixin", "keel$config");
        }
    }

    private static void checkEditorTarget(String mixin, String name) throws IOException {
        var node = read("dev/keel/mc/mixin/" + mixin);
        var target = node.invisibleAnnotations.stream().filter(a -> a.desc.endsWith("/Mixin;")).findFirst().orElseThrow();
        var type = (Type) ((List<?>) attribute(target, "value")).get(0);
        var handler = hook(mixin, name);
        var args = Type.getArgumentTypes(handler.desc);
        var result = args[args.length - 1].getInternalName().endsWith("Returnable") ? Type.BOOLEAN_TYPE : Type.VOID_TYPE;
        var descriptor = Type.getMethodDescriptor(result, Arrays.copyOf(args, args.length - 1));
        var method = selector(handler);
        assertTrue(read(type.getInternalName()).methods.stream().anyMatch(m ->
                descriptor.equals(m.desc) && (method.equals(m.name) || method.equals(m.name + m.desc))),
                type + "." + method + descriptor);
    }

    @Test
    void debugKeyCallAndCapturedArgumentsMatch() throws IOException {
        var hook = hook("KeyboardHandlerMixin", "keel$debugKey");
        var at = (List<?>) attribute(injection(hook), "at");
        var target = attribute((AnnotationNode) at.get(0), "target");
        var keyboard = read("net/minecraft/client/KeyboardHandler");
        // ModifyExpressionValue receives the original boolean before the enclosing method arguments.
        var args = Type.getArgumentTypes(hook.desc);
        assertEquals(Type.BOOLEAN_TYPE, args[0]);
        var descriptor = Type.getMethodDescriptor(Type.VOID_TYPE, Arrays.copyOfRange(args, 1, args.length));
        var signature = selector(hook) + descriptor;
        var method = keyboard.methods.stream().filter(m -> signature.equals(m.name + m.desc))
                .findFirst().orElseThrow(() -> new AssertionError(signature));
        assertTrue(invokes(method, target), "Missing debug key call " + target);
    }

    @Test
    void hudCallbackCapturesTheRenderArguments() throws IOException {
        var hook = hook("GuiMixin", "keel$renderOverlays");
        var method = selector(hook);
        // SRG targets compile against vanilla. ForgeGui overrides Gui.render in production.
        if (method.equals("m_280421_") || method.equals("m_93030_")) method = "render";
        var gui = read(MixinTargetTest.class.getResource("/net/minecraft/client/gui/Hud.class") == null
                ? "net/minecraft/client/gui/Gui" : "net/minecraft/client/gui/Hud");
        var args = Type.getArgumentTypes(hook.desc);
        var signature = method + Type.getMethodDescriptor(Type.VOID_TYPE, Arrays.copyOf(args, args.length - 1));
        assertTrue(gui.methods.stream().anyMatch(m -> signature.equals(m.name + m.desc)), signature);
    }

    @Test
    void loginQueryTargetsAnExistingMethod() throws IOException {
        var method = selector(hook("ServerLoginMixin", "keel$negotiate"));
        var login = read("net/minecraft/server/network/ServerLoginPacketListenerImpl");
        assertTrue(login.methods.stream().anyMatch(m -> method.equals(m.name) && m.desc.endsWith(")V")), method);
    }

    //? if fabriclogin {
    @Test
    void earlyLoginSharesTheVanillaGateAndSkipsNegotiatedCompression() throws IOException {
        var login = read("dev/keel/mc/mixin/ServerLoginMixin");
        assertTrue(login.interfaces.contains("dev/keel/mc/fabric/LoginGate"));
        var addon = read("dev/keel/mc/mixin/FabricLoginMixin");
        assertTrue(addon.invisibleAnnotations.stream().anyMatch(a -> a.desc.endsWith("/Pseudo;")));
        var query = hook("FabricLoginMixin", "keel$beforeQueries");
        var compression = hook("FabricLoginMixin", "keel$skipZlib");
        assertEquals("queryTick", selector(query));
        assertTrue(invokes(query, "Ldev/keel/mc/fabric/LoginGate;keel$loginReady()Z"));
        assertEquals("sendCompressionPacket", selector(compression));
        assertTrue(invokes(compression, "Ldev/keel/netty/KeelSession;active(Lio/netty/channel/Channel;)Z"));
        for (var hook : List.of(query, compression)) {
            var inject = injection(hook);
            assertEquals("HEAD", attribute((AnnotationNode) ((List<?>) attribute(inject, "at")).get(0), "value"));
            assertEquals(true, attribute(inject, "cancellable"));
        }
    }
    //?}

    @Test
    void terrainFormatMatchesTheGameWriters() throws IOException {
        var encoder = hook("PacketEncoderMixin", "keel$encoded");
        var format = Arrays.stream(encoder.instructions.toArray())
                .filter(i -> i instanceof FieldInsnNode field && field.owner.equals("dev/keel/netty/chunk/ChunkCache$Format"))
                .map(i -> ((FieldInsnNode) i).name).findFirst().orElseThrow();
        if (format.equals("BITSET_SECTIONS")) {
            var packet = read("net/minecraft/network/protocol/game/ClientboundLevelChunkPacket");
            assertTrue(packet.fields.stream().anyMatch(field -> field.name.equals("availableSections")
                    && field.desc.equals("Ljava/util/BitSet;")));
            assertEquals(1, writerCalls("PalettedContainer", "writeLongArray"));
            return;
        }
        boolean fluid = format.equals("COMPACT") || format.equals("BLOCK_BIOMES");
        boolean fixed = fluid || format.equals("FIXED_PALETTES");
        assertEquals(fluid ? 2 : 1, writerCalls("LevelChunkSection", "writeShort"), format);
        assertEquals(1, writerCalls("PalettedContainer$Data", fixed ? "writeFixedSizeLongArray" : "writeLongArray"), format);
        var packet = read("net/minecraft/network/protocol/game/ClientboundLevelChunkPacketData");
        var maps = packet.fields.stream().filter(field -> field.name.equals("heightmaps")).findFirst().orElseThrow();
        assertEquals(fixed ? "Ljava/util/Map;" : "Lnet/minecraft/nbt/CompoundTag;", maps.desc, format);
    }

    private static long writerCalls(String owner, String name) throws IOException {
        return read("net/minecraft/world/level/chunk/" + owner).methods.stream()
                .filter(method -> method.name.equals("write"))
                .flatMap(method -> Arrays.stream(method.instructions.toArray()))
                .filter(i -> i instanceof MethodInsnNode call && call.name.equals(name)).count();
    }

    @Test
    void optionalEncryptionExtensionDelegatesToMinecraft() throws IOException {
        var hook = hook("ConnectionEncryptionMixin", "keel$extensionEncryption");
        var inject = injection(hook);
        //? if loginoptions {
        /*assertEquals("setupEncryption(Ljavax/crypto/SecretKey;Ljavax/crypto/SecretKey;"
                + "Lnet/minecraft/util/crypto/StreamCryptoUtils$IVPair;)V", selector(hook));
        var ivPair = "Lnet/minecraft/util/crypto/StreamCryptoUtils$IVPair;";
        assertTrue(invokes(hook, ivPair + "clientToServer()Ljavax/crypto/spec/IvParameterSpec;"));
        assertTrue(invokes(hook, ivPair + "serverToClient()Ljavax/crypto/spec/IvParameterSpec;"));
        *///?} else {
        assertEquals("setupEncryption(Ljavax/crypto/SecretKey;)V", selector(hook));
        //?}
        assertEquals(false, attribute(inject, "remap"));
        assertEquals(0, attribute(inject, "require"));
        assertEquals(0, attribute(inject, "expect"));
        assertEquals(true, attribute(inject, "cancellable"));
        assertTrue(invokes(hook, "Ldev/keel/netty/QuicChannel;encryptionEnabled()Z"));
        assertTrue(invokes(hook, "Lnet/minecraft/network/Connection;setEncryptionKey"
                + "(Ljavax/crypto/Cipher;Ljavax/crypto/Cipher;)V"));
    }

    @Test
    void optionalVoiceChatHookRunsBeforeTheHostDisconnects() throws IOException {
        var mixin = read("dev/keel/mc/mixin/VoiceChatLanMixin");
        assertTrue(mixin.invisibleAnnotations.stream().anyMatch(a -> a.desc.endsWith("/Pseudo;")));
        var target = mixin.invisibleAnnotations.stream().filter(a -> a.desc.endsWith("/Mixin;"))
                .findFirst().orElseThrow();
        assertEquals(List.of("de.maxhenkel.voicechat.voice.client.ClientManager"), attribute(target, "targets"));
        var hook = hook("VoiceChatLanMixin", "keel$keepVoicePort");
        var inject = injection(hook);
        assertEquals("onPublishServer(I)V", selector(hook));
        assertEquals("HEAD", attribute((AnnotationNode) ((List<?>) attribute(inject, "at")).get(0), "value"));
        assertEquals(true, attribute(inject, "cancellable"));
        assertEquals(0, attribute(inject, "require"));
        assertEquals(0, attribute(inject, "expect"));
    }

    @Test
    void largeFrameHookPrecedesKryptonRenoCancellation() throws IOException {
        var mixin = read("dev/keel/mc/mixin/KryptonFrameMixin");
        var target = mixin.invisibleAnnotations.stream().filter(a -> a.desc.endsWith("/Mixin;"))
                .findFirst().orElseThrow();
        assertTrue((int) attribute(target, "priority") < 1000);
        var inject = injection(hook("KryptonFrameMixin", "keel$largeClientboundFrame"));
        assertEquals("HEAD", attribute((AnnotationNode) ((List<?>) attribute(inject, "at")).get(0), "value"));
        assertEquals(true, attribute(inject, "cancellable"));
    }

    @Test
    void networkAndSettingsInjectionPointsExistInTheGame() throws IOException {
        for (String name : List.of("ConnectionMixin", "ConnectionPipelineMixin", "ConnectionEncryptionMixin",
                "PacketEncoderMixin", "PacketDecoderMixin", "KryptonFrameMixin", "PlayerListMixin", "ServerConnectionListenerMixin",
                "ServerKeepAliveMixin", "ServerLoginMixin", "OptionsMixin", "CommandsMixin")) {
            checkInjections(name);
        }
    }

    @Test
    void chunkSchedulingInjectionPointsExistInTheGame() throws IOException {
        if (MixinTargetTest.class.getResource("/net/minecraft/server/network/PlayerChunkSender.class") == null) {
            checkInjections("TrackingOrderMixin");
            // Pluto overwrites both methods at priority 1000 and moves the calls into helpers.
            // Mixin checks priority before it checks how many calls the redirect matched.
            var tracking = read("dev/keel/mc/mixin/TrackingOrderMixin");
            var mixin = tracking.invisibleAnnotations.stream()
                    .filter(a -> a.desc.endsWith("/Mixin;")).findFirst().orElseThrow();
            assertTrue((int) attribute(mixin, "priority") > 1000);
            var redirect = hook("TrackingOrderMixin", "keel$track").visibleAnnotations.stream()
                    .filter(a -> a.desc.endsWith("/Redirect;")).findFirst().orElseThrow();
            assertEquals(0, attribute(redirect, "require"));
            assertEquals(0, attribute(redirect, "expect"));
        } else {
            checkInjections("PlayerChunkSenderMixin");
            checkInjections("ChunkMapMixin");
            checkInjections("ChunkBatchMixin");
        }
    }

    //? if >=1.21 && <1.21.2 {
    @Test
    void unloadPassTargetsOnlyTheQueueTimeCheck() throws IOException {
        var map = read("net/minecraft/server/level/ChunkMap");
        var method = map.methods.stream().filter(m -> m.name.equals("processUnloads")).findFirst().orElseThrow();
        var calls = Arrays.stream(method.instructions.toArray())
                .filter(i -> i instanceof MethodInsnNode)
                .map(i -> (MethodInsnNode) i)
                .filter(m -> m.owner.equals("java/util/Queue") || m.owner.equals("java/util/function/BooleanSupplier"))
                .map(m -> m.name).toList();
        assertEquals(List.of("getAsBoolean", "size", "getAsBoolean", "poll", "getAsBoolean"), calls);
        assertTrue(map.methods.stream().anyMatch(m -> m.name.equals("tick")
                && invokes(m, "Lnet/minecraft/server/level/ChunkMap;processUnloads(Ljava/util/function/BooleanSupplier;)V")));
    }
    //?}

    private static void checkInjections(String name) throws IOException {
        var mixin = read("dev/keel/mc/mixin/" + name);
        var annotation = mixin.invisibleAnnotations.stream().filter(a -> a.desc.endsWith("/Mixin;")).findFirst().orElseThrow();
        var owner = (Type) ((List<?>) attribute(annotation, "value")).get(0);
        var game = read(owner.getInternalName());
        for (var hook : mixin.methods) {
            if (hook.visibleAnnotations == null) continue;
            for (var injection : hook.visibleAnnotations) {
                if (injection.values == null || !injection.values.contains("at")) continue;
                var points = attribute(injection, "at");
                // Forge and Fabric use different annotation shapes for @At.
                var sites = points instanceof List<?> list ? list : List.of(points);
                for (var selector : (List<?>) attribute(injection, "method")) {
                    var targets = game.methods.stream().filter(m -> selector.equals(m.name)
                            || selector.equals(m.name + m.desc)).toList();
                    var label = name + "." + hook.name + " -> " + game.name + "." + selector;
                    // This method is merged into Connection by Krypton or Pluto.
                    if (name.equals("ConnectionEncryptionMixin") && hook.name.equals("keel$extensionEncryption")) continue;
                    assertFalse(targets.isEmpty(), label);
                    for (var entry : sites) {
                        var at = (AnnotationNode) entry;
                        if ("INVOKE".equals(attribute(at, "value"))) {
                            var call = attribute(at, "target");
                            assertTrue(targets.stream().anyMatch(m -> invokes(m, call)), label + " missing " + call);
                        } else if ("CONSTANT".equals(attribute(at, "value"))) {
                            assertTrue(targets.stream().flatMap(m -> Arrays.stream(m.instructions.toArray()))
                                    .anyMatch(i -> i instanceof LdcInsnNode literal && Long.valueOf(15000L).equals(literal.cst)),
                                    label + " missing keepalive timeout");
                        }
                    }
                }
            }
        }
    }

    private static boolean invokes(MethodNode method, Object target) {
        for (var instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call
                    && target.equals("L" + call.owner + ";" + call.name + call.desc)) return true;
        }
        return false;
    }
}
