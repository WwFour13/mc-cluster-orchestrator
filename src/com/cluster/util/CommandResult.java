package com.cluster.util;


/** Captured stdout, stderr, and exit code from an external subprocess invocation. */
public record CommandResult(int exitCode, String stdout, String stderr) {}
