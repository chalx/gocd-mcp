package io.gocd.mcp.plugin;

import com.thoughtworks.go.plugin.api.logging.Logger;

import java.util.logging.Level;

/**
 * Safe logging wrapper around GoCD's plugin {@link Logger} that gracefully falls back
 * to {@code java.util.logging} when executed outside GoCD's OSGi runtime (e.g., unit tests).
 */
public final class PluginLogger {
    private final Logger gocdLogger;
    private final java.util.logging.Logger fallbackLogger;

    private PluginLogger(Class<?> clazz) {
        Logger resolved = null;
        try {
            resolved = Logger.getLoggerFor(clazz);
        } catch (Throwable ignored) {
            // Outside GoCD runtime
        }
        this.gocdLogger = resolved;
        this.fallbackLogger = java.util.logging.Logger.getLogger(clazz.getName());
    }

    public static PluginLogger getLogger(Class<?> clazz) {
        return new PluginLogger(clazz);
    }

    public void debug(String message) {
        if (gocdLogger != null) {
            try {
                gocdLogger.debug(message);
                return;
            } catch (Throwable ignored) {
                // Fall through
            }
        }
        fallbackLogger.fine(message);
    }

    public void info(String message) {
        if (gocdLogger != null) {
            try {
                gocdLogger.info(message);
                return;
            } catch (Throwable ignored) {
                // Fall through
            }
        }
        fallbackLogger.info(message);
    }

    public void warn(String message) {
        if (gocdLogger != null) {
            try {
                gocdLogger.warn(message);
                return;
            } catch (Throwable ignored) {
                // Fall through
            }
        }
        fallbackLogger.warning(message);
    }

    public void error(String message) {
        if (gocdLogger != null) {
            try {
                gocdLogger.error(message);
                return;
            } catch (Throwable ignored) {
                // Fall through
            }
        }
        fallbackLogger.severe(message);
    }

    public void error(String message, Throwable throwable) {
        if (gocdLogger != null) {
            try {
                gocdLogger.error(message, throwable);
                return;
            } catch (Throwable ignored) {
                // Fall through
            }
        }
        fallbackLogger.log(Level.SEVERE, message, throwable);
    }
}
