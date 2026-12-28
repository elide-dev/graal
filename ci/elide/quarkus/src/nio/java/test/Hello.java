package test;

import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.impl.ConnectionBase;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Context;

@Path("/hi")
public class Hello {
    @GET
    public String hi(@Context HttpServerRequest request) {
        var channel = ((ConnectionBase) request.connection()).channel();
        if (!(channel instanceof NioSocketChannel) || !(channel.parent() instanceof NioServerSocketChannel)) {
            throw new IllegalStateException("Expected NIO on the request channel, got " + channel.getClass());
        }
        return "hello";
    }
}
