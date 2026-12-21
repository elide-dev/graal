/** The ordinary javac main exits the VM before the diagnostic checkpoint. */
public final class Compile {
    public static void main(String[] args) throws Exception {
        int status = com.sun.tools.javac.Main.compile(args);
        if (status != 0) {
            System.exit(status);
        }
        RssProbe.afterWork();
    }
}
