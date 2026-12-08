package com.archos.shim;

import android.util.Log;

import com.edde746.plezy.log.Log.Level;

/** The slf4j calls Nova's player classes make, on Plezy's log (tag "Nova"), so they reach the web remote's Logs tab. */
public final class Logger {
    private final String name;
    Logger(String name) { this.name = name; }
    private String m(String format, Object... args) {
        if (args == null || args.length == 0) return name + ": " + format;
        StringBuilder sb = new StringBuilder(name).append(": ");
        int i = 0, a = 0;
        while (i < format.length()) {
            int j = format.indexOf("{}", i);
            if (j < 0 || a >= args.length) { sb.append(format, i, format.length()); break; }
            sb.append(format, i, j).append(args[a++]);
            i = j + 2;
        }
        if (a < args.length && args[args.length - 1] instanceof Throwable) sb.append('\n').append(Log.getStackTraceString((Throwable) args[args.length - 1]));
        return sb.toString();
    }
    private static void out(Level level, String text) {
        com.edde746.plezy.log.Log.INSTANCE.log(level, "Nova", null, () -> text);
    }
    private static boolean debug() { return com.edde746.plezy.log.Log.INSTANCE.getMinLevel() == Level.DEBUG; }
    public boolean isDebugEnabled() { return debug(); }
    public boolean isTraceEnabled() { return false; }
    public boolean isInfoEnabled() { return true; }
    public boolean isWarnEnabled() { return true; }
    public void trace(String f, Object... a) { }
    public void debug(String f, Object... a) { if (debug()) out(Level.DEBUG, m(f, a)); }
    public void info(String f, Object... a) { out(Level.INFO, m(f, a)); }
    public void warn(String f, Object... a) { out(Level.WARN, m(f, a)); }
    public void error(String f, Object... a) { out(Level.ERROR, m(f, a)); }
}
