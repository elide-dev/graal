/**
 * The SDK launcher resolves this module only in javac's own VM. The compiler discovers a plugin
 * without enabling implicit annotation processing or adding a dependency to user code.
 */
module dev.elide.javac {
    requires jdk.compiler;
    // javac instantiates a processor named explicitly on its command line by reflection.
    exports dev.elide.javac to jdk.compiler;
    provides com.sun.source.util.Plugin with dev.elide.javac.RotePlugin;
}
