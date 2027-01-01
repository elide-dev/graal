package probe;

import jdk.internal.misc.Unsafe;

/** Exercise all three Unsafe intrinsics that take a constant guest reflection field. */
final class FieldAccess {
    private int instance;
    private static Object shared;

    static void check(int value) throws NoSuchFieldException {
        Unsafe unsafe = Unsafe.getUnsafe();
        long offset = unsafe.objectFieldOffset(FieldAccess.class.getDeclaredField("instance"));
        var field = FieldAccess.class.getDeclaredField("shared");
        Object base = unsafe.staticFieldBase(field);
        long global = unsafe.staticFieldOffset(field);

        var holder = new FieldAccess();
        unsafe.putInt(holder, offset, value);
        unsafe.putReference(base, global, holder);
        if (shared != holder || holder.instance != value) {
            throw new AssertionError("Incorrect guest field offsets or static base");
        }
    }
}
