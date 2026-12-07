package com.tencent.supersonic.headless.core.utils;

/**
 * Thrown when a non-SELECT (write) SQL statement is submitted to the read-only SQL executor.
 */
public class ReadOnlySqlViolationException extends RuntimeException {

    public ReadOnlySqlViolationException(String message) {
        super(message);
    }
}
