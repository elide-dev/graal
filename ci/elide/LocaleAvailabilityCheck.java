import java.util.Locale;
import java.util.Set;

import org.graalvm.shadowed.com.ibm.icu.impl.ICUData;
import org.graalvm.shadowed.com.ibm.icu.util.LocaleAvailability;

/** Run against a full or trimmed ICU jar, or as a native executable. */
public final class LocaleAvailabilityCheck {
    private static void check(Set<Locale> inventory, String tag, boolean expected) {
        if (inventory.contains(Locale.forLanguageTag(tag)) != expected) {
            throw new AssertionError(tag + " expected availability " + expected);
        }
    }

    private static boolean packaged(String name) {
        return ICUData.exists(ICUData.ICU_BUNDLE + "/" + name);
    }

    public static void main(String[] args) {
        Set<Locale> formatting = LocaleAvailability.formatting();
        Set<Locale> plural = LocaleAvailability.pluralRules();
        Set<Locale> breaks = LocaleAvailability.segmentation();
        for (String tag : new String[]{"af", "ar", "tr", "es", "zh-TW"}) {
            check(formatting, tag, packaged(Locale.forLanguageTag(tag).getLanguage() + ".res"));
            check(plural, tag, packaged("plurals.res"));
            check(breaks, tag, packaged("brkitr/char.brk") && packaged("brkitr/word.brk") && packaged("brkitr/sent.brk"));
        }
        for (String tag : new String[]{"af", "ar", "tr"}) {
            check(formatting, tag, args[0].equals("full"));
        }
        check(plural, "es", !args[0].equals("missing"));
        check(breaks, "es", !args[0].equals("missing"));
        check(formatting, "zh-TW", true);
        check(formatting, "es", true);
        for (Set<Locale> inventory : java.util.List.of(formatting, plural, breaks)) {
            try {
                inventory.clear();
                throw new AssertionError("Mutable locale inventory");
            } catch (UnsupportedOperationException expected) {
                // Immutable even for a missing service.
            }
        }
        System.out.println(formatting.size() + " formatting, " + plural.size() + " plural, " + breaks.size() + " segmentation");
    }
}
