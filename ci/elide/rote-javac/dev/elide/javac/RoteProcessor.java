package dev.elide.javac;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import javax.tools.StandardLocation;

import com.sun.source.util.JavacTask;
import com.sun.source.util.TaskEvent;
import com.sun.source.util.TaskListener;

/**
 * Explicit annotation processor for consumers that manage their own javac invocation. No
 * processor service registration is installed. Output must be a dedicated class directory.
 */
@SupportedAnnotationTypes("*")
public final class RoteProcessor extends AbstractProcessor {
    private final Set<String> pending = new HashSet<>();
    private boolean failed;

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latestSupported();
    }

    @Override
    public synchronized void init(ProcessingEnvironment environment) {
        super.init(environment);
        if (getClass().getModule().isNamed() && new RotePlugin().autoStart() && !"false".equalsIgnoreCase(System.getProperty("svm.rote.javac"))) {
            // The SDK plugin already sees this compilation, including javac diagnostics.
            return;
        }
        JavacTask.instance(environment).addTaskListener(new TaskListener() {
            private Path directory;

            @Override
            public void finished(TaskEvent event) {
                try {
                    if (event.getKind() == TaskEvent.Kind.GENERATE && event.getTypeElement() != null) {
                        var elements = environment.getElementUtils();
                        var type = event.getTypeElement();
                        String binary = elements.getBinaryName(type).toString();
                        pending.remove(binary);
                        if (directory != null) {
                            return;
                        }
                        var module = elements.getModuleOf(type);
                        if (module != null && !module.isUnnamed()) {
                            return;
                        }
                        String path = binary.replace('.', '/') + ".class";
                        var file = environment.getFiler().getResource(StandardLocation.CLASS_OUTPUT, "", path);
                        if (!"file".equals(file.toUri().getScheme()) || !"file".equals(event.getSourceFile().toUri().getScheme())) {
                            return;
                        }
                        Path root = Path.of(file.toUri()).toRealPath();
                        for (int i = 0; i < Path.of(path).getNameCount(); i++) {
                            root = root.getParent();
                        }
                        if (root.getParent() != null && !Files.isSameFile(root, Path.of(".")) && !Path.of(event.getSourceFile().toUri()).toRealPath().startsWith(root)) {
                            directory = root;
                        }
                    } else if (event.getKind() == TaskEvent.Kind.COMPILATION && directory != null && pending.isEmpty() && !failed) {
                        NativeDeclarations.writeDirectory(directory);
                    }
                } catch (IOException | RuntimeException e) {
                    if (Boolean.getBoolean("svm.rote.javac.trace")) {
                        System.err.println("Skipping Rote facts (" + e.getMessage() + ")");
                    }
                }
            }
        });
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        // javac can emit one class before reporting an error in another. A failed compilation
        // also has a COMPILATION event, so wait for every root from every processing round.
        failed |= roundEnv.errorRaised();
        for (var root : roundEnv.getRootElements()) {
            if (root instanceof TypeElement type) {
                pending.add(processingEnv.getElementUtils().getBinaryName(type).toString());
            }
        }
        return false;
    }
}
