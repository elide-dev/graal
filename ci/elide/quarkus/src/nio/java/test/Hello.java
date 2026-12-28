package test;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;

@Path("/hi")
public class Hello {
    @GET
    public String hi() {
        return "hello";
    }
}
