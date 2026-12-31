package probe;

import java.io.IOException;
import java.io.UncheckedIOException;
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

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
        if (generated || round.processingOver()) {
            return false;
        }
        for (var element : round.getElementsAnnotatedWith(Deprecated.class)) {
            // Exercise interface dispatch from interpreted bytecode into javac's AOT implementation.
            var name = processingEnv.getElementUtils().getPackageOf(element).getQualifiedName();
            if (!name.contentEquals("client")) {
                throw new AssertionError(name);
            }
            try (var out = processingEnv.getFiler().createSourceFile("client.Generated", element).openWriter()) {
                out.write("package client; final class Generated { static int value() { return 42; } }");
                generated = true;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return true;
    }
}
