package test;

import dev.elide.bemo.transport.NativeIoHandler;
import dev.elide.bemo.transport.NativeServerSocketChannel;
import dev.elide.bemo.transport.NativeSocketChannel;
import io.netty.channel.IoEventLoop;
import io.smallrye.common.annotation.NonBlocking;
import io.smallrye.common.annotation.RunOnVirtualThread;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.impl.ConnectionBase;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Context;

@Path("/hi")
public class Hello {
    @GET
    @NonBlocking
    public String hi(@Context HttpServerRequest request) {
        checkTransport(request, true);
        return "hello";
    }

    @GET
    @Path("virtual")
    @RunOnVirtualThread
    public String virtual(@Context HttpServerRequest request) {
        checkTransport(request, false);
        if (!Thread.currentThread().isVirtual()) {
            throw new IllegalStateException("Expected a virtual thread");
        }
        return "virtual";
    }

    private static void checkTransport(HttpServerRequest request, boolean onEventLoop) {
        var channel = ((ConnectionBase) request.connection()).channel();
        if (!(channel instanceof NativeSocketChannel) || !(channel.parent() instanceof NativeServerSocketChannel) ||
                !(channel.eventLoop() instanceof IoEventLoop loop) || !loop.isIoType(NativeIoHandler.class) || loop.inEventLoop() != onEventLoop) {
            throw new IllegalStateException("Expected Bemo on the request channel, got " + channel.getClass());
        }
    }
}
