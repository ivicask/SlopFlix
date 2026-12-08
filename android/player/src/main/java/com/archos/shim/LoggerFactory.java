package com.archos.shim;

public final class LoggerFactory {
    public static Logger getLogger(Class<?> c) { return new Logger(c.getSimpleName()); }
    public static Logger getLogger(String n) { return new Logger(n); }
}
