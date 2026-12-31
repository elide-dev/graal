/** Exercise virtual calls, interface dispatch, and open-world type checks without a JIT. */
public final class OpenDispatch {
    interface Operation {
        int apply(int value);
    }

    abstract static class Base implements Operation {
        abstract int delta();

        @Override
        public int apply(int value) {
            return value + delta();
        }
    }

    static final class Increment extends Base {
        @Override
        int delta() {
            return 1;
        }
    }

    static final class Decrement extends Base {
        @Override
        int delta() {
            return -1;
        }
    }

    private static void check(Object value, Object array, int expected) {
        if (!(value instanceof Operation op) || op.apply(42) != expected ||
                        (value instanceof Increment) != (expected > 42) ||
                        !(array instanceof Operation[][] operations) || operations[0][0] != value ||
                        array instanceof Operation[] || array instanceof String[][]) {
            throw new AssertionError(value);
        }
    }

    public static void main(String[] args) {
        if (args.length == 0) {
            var up = new Increment();
            check(up, new Increment[][]{{up}}, 43);
        } else {
            var down = new Decrement();
            check(down, new Decrement[][]{{down}}, 41);
        }
        System.out.println("Open-world dispatch passed");
    }
}
