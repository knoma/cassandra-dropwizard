package com.knoma.web.async;

import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;

/**
 * Consumes a Reactive Streams publisher with plain blocking calls on a virtual thread, with backpressure.
 * <ul>
 *   <li>It requests {@code window} items up front, then one more each time the consumer takes one, so the publisher
 *   is never more than {@code window} items ahead of the consumer. When the consumer is slow (a slow HTTP client),
 *   demand stops, and the driver stops fetching pages from Cassandra.</li>
 *   <li>{@link #onNext} runs on the publisher's thread (the driver's Netty I/O thread) and never blocks: the queue
 *   always has room for everything requested, plus the final completion or error signal.</li>
 * </ul>
 */
public final class BlockingSubscriber<T> implements Subscriber<T> {

    private static final Object COMPLETE = new Object();

    private record Failure(Throwable error) {
    }

    private final int window;
    private final BlockingQueue<Object> signals;
    private final CompletableFuture<Void> started = new CompletableFuture<>();
    private volatile Subscription subscription;

    public BlockingSubscriber(int window) {
        if (window < 1) {
            throw new IllegalArgumentException("window must be at least 1");
        }
        this.window = window;
        this.signals = new ArrayBlockingQueue<>(window + 1);
    }

    /**
     * Completes when the publisher has produced its first item or finished, and fails if it fails first. Waiting for
     * this before committing an HTTP response lets an early Cassandra failure still become an error status.
     */
    public CompletionStage<Void> started() {
        return started;
    }

    /** The next item, or {@code null} once the publisher has completed. Rethrows the publisher's error. */
    @SuppressWarnings("unchecked")
    public T next() throws InterruptedException {
        Object signal = signals.take();
        if (signal == COMPLETE) {
            signals.add(COMPLETE); // stay completed for any further call
            return null;
        }
        if (signal instanceof Failure failure) {
            throw new CompletionException(failure.error());
        }
        subscription.request(1); // one taken, so one more may come
        return (T) signal;
    }

    /** Stops the publisher, e.g. when the client went away. */
    public void cancel() {
        Subscription current = subscription;
        if (current != null) {
            current.cancel();
        }
    }

    @Override
    public void onSubscribe(Subscription subscription) {
        this.subscription = subscription;
        subscription.request(window);
    }

    @Override
    public void onNext(T item) {
        signals.add(item); // never full: at most `window` requested and not yet taken
        started.complete(null);
    }

    @Override
    public void onError(Throwable error) {
        signals.add(new Failure(error));
        started.completeExceptionally(error);
    }

    @Override
    public void onComplete() {
        signals.add(COMPLETE);
        started.complete(null);
    }
}
