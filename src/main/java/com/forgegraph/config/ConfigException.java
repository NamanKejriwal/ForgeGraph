package com.forgegraph.config;

/** Thrown when {@code build.json} cannot be read, parsed or validated. Aborts the build before planning. */
public final class ConfigException extends RuntimeException {

    public ConfigException(String message) {
        super(message);
    }

    public ConfigException(String message, Throwable cause) {
        super(message, cause);
    }
}
