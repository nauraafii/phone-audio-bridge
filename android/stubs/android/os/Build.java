package android.os;

public class Build {
    public static class VERSION {
        /* Non-constant init prevents javac from constant-folding SDK_INT checks. */
        public static final int SDK_INT;

        static {
            SDK_INT = 0;
        }
    }
}
