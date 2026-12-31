package client;

@Deprecated
public final class Client {
    public static void main(String[] args) {
        if (Generated.value() != 42) {
            throw new AssertionError();
        }
        System.out.println("Runtime annotation processor passed");
    }
}
