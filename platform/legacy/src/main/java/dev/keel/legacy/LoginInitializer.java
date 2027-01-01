package dev.keel.legacy;

import dev.keel.netty.TcpLogin;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;

/** Arm the 1.16.5 TCP listener only when the outgoing handshake selects login. */
public final class LoginInitializer extends ChannelInitializer<Channel> {
    private final ChannelHandler minecraft;

    public LoginInitializer(ChannelHandler minecraft) { this.minecraft = minecraft; }

    @Override protected void initChannel(Channel channel) {
        channel.pipeline().addLast(minecraft);
        if (!LegacyNetwork.clientSettings().clientTcpEnabled()) return;
        channel.pipeline().addAfter("prepender", "keel_intention", new ChannelOutboundHandlerAdapter() {
            @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                ctx.pipeline().remove(this);
                if (msg instanceof ByteBuf) {
                    ByteBuf handshake = (ByteBuf) msg;
                    if (handshake.isReadable() && handshake.getByte(handshake.readerIndex()) == 0
                            && handshake.getByte(handshake.writerIndex() - 1) == 2) {
                        TcpLogin.listen(ctx.channel(), LegacyNetwork.clientSettings());
                    }
                }
                ctx.write(msg, promise);
            }
        });
    }
}
