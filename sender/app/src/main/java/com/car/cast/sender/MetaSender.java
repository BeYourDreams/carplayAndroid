package com.car.cast.sender;

/** Static hook so music/nav listeners can push META frames over the active sender connection. */
public final class MetaSender {
    interface Sink { void sendMeta(String json); }
    private static volatile Sink sink;

    static void set(Sink s) { sink = s; }
    static void clear(Sink s) { if (sink == s) sink = null; }

    public static void send(String json) {
        Sink s = sink;
        if (s != null) {
            try { s.sendMeta(json); } catch (Exception ignored) { }
        }
    }
}
