package test;

import java.util.concurrent.ThreadFactory;

import dev.elide.bemo.transport.NativeIoHandler;
import dev.elide.bemo.transport.NativeServerSocketChannel;
import dev.elide.bemo.transport.NativeSocketChannel;
import dev.elide.bemo.transport.TransportNative;
import dev.elide.bemo.transport.Workload;
import dev.elide.bemo.transport.svm.CapiTransportNative;
import io.netty.channel.ChannelFactory;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.IoHandlerFactory;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.InternetProtocolFamily;
import io.quarkus.runtime.annotations.RegisterForReflection;
import io.vertx.core.internal.VertxBootstrap;
import io.vertx.core.spi.VertxServiceProvider;
import io.vertx.core.spi.transport.Transport;

/** TCP-only transport for the native Quarkus REST smoke test. */
@RegisterForReflection
public final class BemoTransport implements VertxServiceProvider, Transport {
    private TransportNative api;

    @Override
    public void init(VertxBootstrap builder) {
        api = new CapiTransportNative();
        if (api.version() != TransportNative.ABI_VERSION) {
            throw new IllegalStateException("Bemo transport ABI mismatch");
        }
        builder.transport(this);
    }

    @Override
    public IoHandlerFactory ioHandlerFactory() {
        return NativeIoHandler.newFactory(api, 0, 128, 8L << 20);
    }

    @Override
    public EventLoopGroup eventLoopGroup(int type, int threads, ThreadFactory factory, int ioRatio) {
        EventLoopGroup group = Transport.super.eventLoopGroup(type, threads, factory, ioRatio);
        // Vert.x shuts down the acceptor group before the I/O group.
        if (type == IO_EVENT_LOOP_GROUP) {
            group.terminationFuture().addListener(done -> Workload.close(api, Workload.DEFAULT));
        }
        return group;
    }

    @Override
    public ChannelFactory<NativeServerSocketChannel> serverChannelFactory(boolean domainSocket) {
        if (domainSocket) {
            throw new UnsupportedOperationException("Bemo test transport requires TCP");
        }
        return NativeServerSocketChannel::new;
    }

    @Override
    public ChannelFactory<NativeSocketChannel> channelFactory(boolean domainSocket) {
        if (domainSocket) {
            throw new UnsupportedOperationException("Bemo test transport requires TCP");
        }
        return NativeSocketChannel::new;
    }

    @Override
    public boolean supportFileRegion() {
        return false;
    }

    @Override
    public DatagramChannel datagramChannel(InternetProtocolFamily family) {
        throw new UnsupportedOperationException("Bemo test transport requires TCP");
    }

    @Override
    public ChannelFactory<? extends DatagramChannel> datagramChannelFactory() {
        throw new UnsupportedOperationException("Bemo test transport requires TCP");
    }
}
