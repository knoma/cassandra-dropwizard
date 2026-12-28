package com.knoma.web.async;

import java.time.Duration;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * How resources finish asynchronous work.
 * <ul>
 *   <li><b>Deadline:</b> every request gets a time budget ({@code requestDeadline} in config.yml). The driver's own
 *   timeout covers one query; the deadline also covers requests that run several and anything that hangs. When it
 *   passes, the stage fails with {@link java.util.concurrent.TimeoutException}, which clients see as 503.</li>
 *   <li><b>Thread hop:</b> the driver completes its futures on its Netty I/O threads, and Jersey writes the response
 *   on the thread that completes the returned stage. Serializing there (or blocking on a slow client) would stall
 *   every other Cassandra request, so completion moves to the response executor (one virtual thread per task).</li>
 * </ul>
 */
public final class AsyncCompletion {

    /** Name of the executor that finishes requests. */
    public static final String RESPONSE_EXECUTOR = "person-responses";

    private final Executor responses;
    private final Duration deadline;

    public AsyncCompletion(Executor responses, Duration deadline) {
        this.responses = responses;
        this.deadline = deadline;
    }

    /** Bounds {@code stage} by the request deadline, then continues on the response executor, success or failure. */
    public <T> CompletionStage<T> complete(CompletionStage<T> stage) {
        return stage.toCompletableFuture()
                .copy() // orTimeout completes the future it is called on; don't complete one we don't own
                .orTimeout(deadline.toMillis(), TimeUnit.MILLISECONDS)
                .handleAsync((value, error) -> {
                    if (error != null) {
                        // One CompletionException around the original error, however many layers it arrived in.
                        throw new CompletionException(rootCause(error));
                    }
                    return value;
                }, responses);
    }

    /** The executor that finishes requests, for work that must run there directly. */
    public Executor executor() {
        return responses;
    }

    public Duration deadline() {
        return deadline;
    }

    /** Strips {@link CompletionException} wrappers. */
    public static Throwable rootCause(Throwable error) {
        Throwable cause = error;
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }
}
