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
package com.oracle.svm.guest.hosted.reflect;

import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.MalformedParameterizedTypeException;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Visits generic signatures in the VM that owns the declarations and resolves their type variables.
 * One instance is shared by the analysis threads for the lifetime of a single analysis. Only class
 * mirrors cross back to the builder.
 */
public final class GenericSignatureTypes {
    private final Map<Type, Set<Integer>> processedTypes = new ConcurrentHashMap<>();

    /**
     * Groups newly encountered classes by the number of enclosing generic array dimensions. The
     * builder needs both the class for lookup by name and the array type for reachability.
     */
    public Class<?>[][] collect(AnnotatedElement declaration) {
        List<List<Class<?>>> found = new ArrayList<>();
        switch (declaration) {
            case Class<?> type -> {
                visit(query(type::getTypeParameters), 0, found);
                visit(query(type::getGenericSuperclass), 0, found);
                visit(query(type::getGenericInterfaces), 0, found);
            }
            case Field field -> visit(query(field::getGenericType), 0, found);
            case Executable executable -> {
                visit(query(executable::getTypeParameters), 0, found);
                visit(query(executable::getGenericParameterTypes), 0, found);
                visit(query(executable::getGenericExceptionTypes), 0, found);
                if (executable instanceof Method method) {
                    visit(query(method::getGenericReturnType), 0, found);
                }
            }
            default -> throw new IllegalArgumentException("Unsupported declaration: " + declaration);
        }
        Class<?>[][] result = new Class<?>[found.size()][];
        for (int i = 0; i < found.size(); i++) {
            result[i] = found.get(i).toArray(Class<?>[]::new);
        }
        return result;
    }

    private static <T> T query(Supplier<T> query) {
        try {
            return query.get();
        } catch (MalformedParameterizedTypeException | TypeNotPresentException | LinkageError | AssertionError e) {
            /* Signature parsing will throw the same error at run time. */
            return null;
        }
    }

    private void visit(Type[] types, int dimension, List<List<Class<?>>> found) {
        if (types != null) {
            for (Type type : types) {
                visit(type, dimension, found);
            }
        }
    }

    private void visit(Type type, int dimension, List<List<Class<?>>> found) {
        try {
            if (type == null || !processedTypes.computeIfAbsent(type, unused -> ConcurrentHashMap.newKeySet()).add(dimension)) {
                return;
            }
        } catch (MalformedParameterizedTypeException | TypeNotPresentException | LinkageError e) {
            /* Computing the hash can resolve missing wildcard bounds. Still visit the other types. */
        }

        switch (type) {
            case Class<?> clazz -> {
                while (found.size() <= dimension) {
                    found.add(new ArrayList<>());
                }
                found.get(dimension).add(clazz);
            }
            case TypeVariable<?> variable -> visit(query(variable::getBounds), dimension, found);
            case GenericArrayType array -> visit(query(array::getGenericComponentType), dimension + 1, found);
            case ParameterizedType parameterized -> {
                visit(query(parameterized::getActualTypeArguments), 0, found);
                visit(query(parameterized::getRawType), dimension, found);
                visit(query(parameterized::getOwnerType), 0, found);
            }
            case WildcardType wildcard -> {
                visit(query(wildcard::getLowerBounds), dimension, found);
                visit(query(wildcard::getUpperBounds), dimension, found);
            }
            default -> throw new IllegalArgumentException("Unsupported generic type: " + type);
        }
    }
}
