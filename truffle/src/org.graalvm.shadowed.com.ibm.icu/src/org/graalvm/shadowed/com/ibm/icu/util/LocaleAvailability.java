/*
 * Copyright (c) 2027, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * The Universal Permissive License (UPL), Version 1.0
 *
 * Subject to the condition set forth below, permission is hereby granted to any
 * person obtaining a copy of this software, associated documentation and/or
 * data (collectively the "Software"), free of charge and under any and all
 * copyright rights in the Software, and any and all patent rights owned or
 * freely licensable by each licensor hereunder covering either (i) the
 * unmodified Software as contributed to or provided by such licensor, or (ii)
 * the Larger Works (as defined below), to deal in both
 *
 * (a) the Software, and
 *
 * (b) any piece of software and/or hardware listed in the lrgrwrks.txt file if
 * one is included with the Software each a "Larger Work" to which the Software
 * is contributed by such licensors),
 *
 * without restriction, including without limitation the rights to copy, create
 * derivative works of, display, perform, and distribute the Software and make,
 * use, sell, offer for sale, import, export, have made, and have sold the
 * Software and the Larger Work(s), and to sublicense the foregoing rights on
 * either these or other terms.
 *
 * This license is subject to the following condition:
 *
 * The above copyright notice and either this complete permission notice or at a
 * minimum a reference to the UPL must be included in all copies or substantial
 * portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package org.graalvm.shadowed.com.ibm.icu.util;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;

import org.graalvm.shadowed.com.ibm.icu.impl.ICUData;
import org.graalvm.shadowed.com.ibm.icu.text.PluralRules;

/**
 * Immutable inventories for the packaged ICU data. The embedder selects resources before image
 * construction. ICU's build-time initialization snapshots these sets from that input. On the JVM
 * each inventory is initialized on first use. Callers handle extensions, matching and fallback.
 */
public final class LocaleAvailability {
    private LocaleAvailability() {
    }

    /** Locales with base formatting data for dates and numbers. */
    public static Set<Locale> formatting() {
        return Formatting.LOCALES;
    }

    /** Locales whose language has rules in the global plural data. */
    public static Set<Locale> pluralRules() {
        return Plurals.LOCALES;
    }

    /** Indexed locales with shared character, word and sentence break rules. */
    public static Set<Locale> segmentation() {
        return Segmentation.LOCALES;
    }

    private static final class Formatting {
        static final Set<Locale> LOCALES = has("root.res") ? collect(locale -> has(locale.getLanguage() + ".res") && has(locale.getBaseName() + ".res")) : Set.of();
    }

    private static final class Plurals {
        static final Set<Locale> LOCALES = load();

        private static Set<Locale> load() {
            if (!has("plurals.res")) {
                return Set.of();
            }
            Set<String> languages = new HashSet<>();
            for (ULocale locale : PluralRules.getAvailableULocales()) {
                languages.add(locale.getLanguage());
            }
            return collect(locale -> languages.contains(locale.getLanguage()));
        }
    }

    private static final class Segmentation {
        static final Set<Locale> LOCALES = has("brkitr/root.res") && has("brkitr/char.brk") && has("brkitr/word.brk") && has("brkitr/sent.brk") ? collect(locale -> true) : Set.of();
    }

    private static boolean has(String path) {
        return ICUData.exists(ICUData.ICU_BUNDLE + "/" + path);
    }

    private static Set<Locale> collect(Predicate<ULocale> include) {
        Set<Locale> result = new HashSet<>();
        for (ULocale locale : ULocale.getAvailableLocales()) {
            if (include.test(locale)) {
                result.add(locale.toLocale());
                if (!locale.getScript().isEmpty()) {
                    result.add(new Locale.Builder().setLanguage(locale.getLanguage()).setRegion(locale.getCountry()).build());
                }
            }
        }
        return Set.copyOf(result);
    }
}
