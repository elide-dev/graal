package probe;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;

/** Loaded from the processor path only after native javac has been built. */
public final class Generate extends AbstractProcessor {
    private boolean generated;

    @Override
    public Set<String> getSupportedAnnotationTypes() {
        return Set.of("java.lang.Deprecated");
    }

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latestSupported();
    }

    // Keep this call in the dynamically loaded processor. The Ristretto check sets a low
    // invocation threshold so later iterations execute after code installation.
    private static int next(int value) {
        return value + 1;
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
        if (generated || round.processingOver()) {
            return false;
        }
        Path processor = Path.of("processor.jar").toAbsolutePath();
        if (!Files.isRegularFile(processor)) {
            throw new AssertionError(processor);
        }
        ModuleLayer boot = ModuleLayer.boot();
        if (boot.findModule("java.compiler").orElseThrow() != AbstractProcessor.class.getModule()) {
            throw new AssertionError("The processor and boot layer disagree on java.compiler");
        }
        if (boot.findModule("jdk.graal.compiler.espresso.vmaccess.guest").isPresent()) {
            throw new AssertionError("The image retained the build-time Espresso VMAccess module");
        }
        for (var element : round.getElementsAnnotatedWith(Deprecated.class)) {
            // Exercise interface dispatch from interpreted bytecode into javac's AOT implementation.
            var name = processingEnv.getElementUtils().getPackageOf(element).getQualifiedName();
            if (!name.contentEquals("client")) {
                throw new AssertionError(name);
            }
            try (var out = processingEnv.getFiler().createSourceFile(name + ".Generated", element).openWriter()) {
                int value = 0;
                for (int i = 0; i < 42; i++) {
                    value = next(value);
                }
                out.write("package client; final class Generated { static int value() { return " + value + "; } }");
                generated = true;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return true;
    }
}
