package com.cluster.util;

import java.nio.file.Path;

/** Callback port invoked when an active hosting lease is lost and fail-stop must be triggered. */
@FunctionalInterface
public interface FailStopHandler {
    void failStop(Path rootDir, String reason);
}
