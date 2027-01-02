package com.chunking.engine.worldgen.noise;

// TL hint: doFill -> Add -> BinaryMin
public final class DoFillHints {
    private static final ThreadLocal<int[]> SIGN_ONLY_ABOVE_Y =
            ThreadLocal.withInitial(() -> new int[]{ Integer.MAX_VALUE });

    private DoFillHints() {}

    public static void setSignOnlyAboveY(int y) {
        SIGN_ONLY_ABOVE_Y.get()[0] = y;
    }

    public static void clear() {
        SIGN_ONLY_ABOVE_Y.get()[0] = Integer.MAX_VALUE;
    }

    public static int takeSignOnlyAboveY() {
        int[] box = SIGN_ONLY_ABOVE_Y.get();
        int v = box[0];
        box[0] = Integer.MAX_VALUE;
        return v;
    }
}
