/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */

package probe;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.io.Serial;
import java.io.Serializable;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ListResourceBundle;
import java.util.Locale;
import java.util.ResourceBundle;

import org.graalvm.nativeimage.MissingReflectionRegistrationError;
import org.graalvm.nativeimage.dynamicaccess.AccessCondition;
import org.graalvm.nativeimage.dynamicaccess.ReflectiveAccess;
import org.graalvm.nativeimage.dynamicaccess.ResourceAccess;

/** Checks registration from a user feature and from metadata in a guest-only named module. */
final class GuestRegistrations {
    public interface Operation {
        int apply(int input);
    }

    public interface InferredOperation {
        int apply(int input);
    }

    /** Only the module's reachability metadata names this class. */
    private static final class Configured {
        private final int value;

        private Configured(int value) {
            this.value = value;
        }

        private int plus(int delta) {
            return value + delta;
        }
    }

    static class Parent {
        int value = 40;
    }

    static final class Payload extends Parent implements Serializable {
        @Serial private static final long serialVersionUID = 7L;
        private final int amount;

        private Payload(int amount) {
            this.amount = amount;
            value = -1;
        }
    }

    public static final class Messages extends ListResourceBundle {
        @Override
        protected Object[][] getContents() {
            return new Object[][]{{"origin", "guest"}};
        }
    }

    static void register(ReflectiveAccess registry, ResourceAccess resources, AccessCondition condition) {
        registry.register(AccessCondition.unconditional(), Operation.class);
        Class<?> proxy = registry.registerProxy(condition, Operation.class);
        if (!Proxy.isProxyClass(proxy) || !Operation.class.isAssignableFrom(proxy)) {
            throw new AssertionError("Registration did not return a guest proxy");
        }
        registry.registerForSerialization(condition, Payload.class);
        Module owner = GuestRegistrations.class.getModule();
        resources.register(condition, owner, "probe/*.txt");
        resources.registerResourceBundle(condition, ResourceBundle.getBundle(Messages.class.getName(), Locale.ROOT, owner));
    }

    /** The literal array and the array in the image heap are the only registrations. */
    static void verifyInferredProxies() {
        ClassLoader loader = InferredOperation.class.getClassLoader();
        InferredOperation operation = (InferredOperation) Proxy.newProxyInstance(loader, new Class<?>[]{InferredOperation.class}, (proxy, method, args) -> (int) args[0] + 2);
        if (operation.apply(40) != 42) {
            throw new AssertionError("Incorrect proxy inferred from a guest interface");
        }
        Object empty = Proxy.newProxyInstance(loader, GuestApplication.NO_INTERFACES, (proxy, method, args) -> null);
        if (!Proxy.isProxyClass(empty.getClass())) {
            throw new AssertionError("Missing proxy for a build-time array of zero interfaces");
        }
    }

    static void verifyProxy(String name, boolean enabled) throws ClassNotFoundException {
        Class<?> api = Class.forName(name);
        try {
            Operation operation = (Operation) Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[]{api}, (proxy, method, args) -> (int) args[0] + 2);
            if (!enabled || operation.apply(40) != 42) {
                throw new AssertionError("Incorrect conditional proxy registration");
            }
        } catch (MissingReflectionRegistrationError e) {
            if (enabled) {
                throw e;
            }
        }
    }

    static void verifyResource(String name, boolean enabled) throws IOException {
        try (var input = GuestRegistrations.class.getResourceAsStream(name)) {
            if ((input != null) != enabled) {
                throw new AssertionError("Incorrect conditional module resource");
            }
            if (input != null && !new String(input.readAllBytes(), StandardCharsets.UTF_8).equals("from the guest module")) {
                throw new AssertionError("Incorrect module resource content");
            }
        } catch (Error e) {
            if (enabled || !e.getClass().getName().equals("com.oracle.svm.core.jdk.resources.MissingResourceRegistrationError")) {
                throw e;
            }
        }
    }

    static void verifyBundle(String name, Module module, boolean enabled) {
        try {
            ResourceBundle messages = ResourceBundle.getBundle(name, Locale.ROOT, module);
            if (!enabled || !"guest".equals(messages.getString("origin"))) {
                throw new AssertionError("Incorrect module bundle registration");
            }
        } catch (Error e) {
            if (enabled || !e.getClass().getName().equals("com.oracle.svm.core.jdk.resources.MissingResourceRegistrationError")) {
                throw e;
            }
        }
    }

    static void verifyMetadata(String name) throws ReflectiveOperationException {
        Class<?> type = Class.forName(name);
        Object instance = type.getDeclaredConstructor(int.class).newInstance(41);
        if (type.getDeclaredField("value").getInt(instance) != 41 || (int) type.getDeclaredMethod("plus", int.class).invoke(instance, 1) != 42) {
            throw new AssertionError("Incorrect member registration from the guest module");
        }
    }

    static void verifySerializationUnavailable() {
        try {
            ObjectStreamClass.lookup(Payload.class);
            throw new AssertionError("Serialization allowed before the trigger was reached");
        } catch (LinkageError e) {
            if (!e.getClass().getName().equals("com.oracle.svm.core.reflect.serialize.MissingSerializationRegistrationError")) {
                throw e;
            }
        }
    }

    static void verifySerialization() throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var stream = new ObjectOutputStream(bytes)) {
            stream.writeObject(new Payload(2));
        }
        try (var stream = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            var restored = (Payload) stream.readObject();
            if (restored.value != 40 || restored.amount != 2) {
                throw new AssertionError("Deserialization must call the non-serializable parent's constructor");
            }
        }
    }
}
