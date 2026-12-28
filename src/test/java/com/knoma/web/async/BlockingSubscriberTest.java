package com.knoma.web.async;

import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class BlockingSubscriberTest {

    /** Emits 0..count-1 synchronously as demand arrives, recording how far ahead of the consumer it ever got. */
    private static final class CountingPublisher implements Publisher<Integer> {
        final int count;
        final RuntimeException failAt; // thrown as onError after all items, if set
        long requested;
        int emitted;
        long maxOutstanding;
        boolean cancelled;

        CountingPublisher(int count, RuntimeException failAt) {
            this.count = count;
            this.failAt = failAt;
        }

        @Override
        public void subscribe(Subscriber<? super Integer> subscriber) {
            subscriber.onSubscribe(new Subscription() {
                @Override
                public void request(long n) {
                    requested += n;
                    maxOutstanding = Math.max(maxOutstanding, requested - emitted);
                    while (!cancelled && emitted < requested && emitted < count) {
                        subscriber.onNext(emitted++);
                    }
                    if (!cancelled && emitted == count) {
                        cancelled = true; // terminal: signal once
                        if (failAt != null) {
                            subscriber.onError(failAt);
                        } else {
                            subscriber.onComplete();
                        }
                    }
                }

                @Override
                public void cancel() {
                    cancelled = true;
                }
            });
        }
    }

    @Test
    public void neverRequestsMoreThanTheWindowAheadOfTheConsumer() throws InterruptedException {
        CountingPublisher publisher = new CountingPublisher(50, null);
        BlockingSubscriber<Integer> subscriber = new BlockingSubscriber<>(3);
        publisher.subscribe(subscriber);

        List<Integer> taken = new ArrayList<>();
        for (Integer item = subscriber.next(); item != null; item = subscriber.next()) {
            taken.add(item);
        }

        assertThat(taken.size(), is(50));
        assertThat(taken.get(0), is(0));
        assertThat(taken.get(49), is(49)); // in order
        assertThat(publisher.maxOutstanding, lessThanOrEqualTo(3L));
        assertThat(subscriber.next(), is(nullValue())); // stays completed
        assertThat(subscriber.started().toCompletableFuture().isDone(), is(true));
    }

    @Test
    public void rethrowsThePublishersErrorAfterTheItemsBeforeIt() throws InterruptedException {
        CountingPublisher publisher = new CountingPublisher(2, new IllegalStateException("boom"));
        BlockingSubscriber<Integer> subscriber = new BlockingSubscriber<>(10);
        publisher.subscribe(subscriber);

        assertThat(subscriber.next(), is(0));
        assertThat(subscriber.next(), is(1));
        CompletionException error = assertThrows(CompletionException.class, subscriber::next);
        assertThat(error.getCause().getMessage(), is("boom"));
    }

    @Test
    public void startedFailsWhenThePublisherFailsFirst() {
        CountingPublisher publisher = new CountingPublisher(0, new IllegalStateException("down"));
        BlockingSubscriber<Integer> subscriber = new BlockingSubscriber<>(4);
        publisher.subscribe(subscriber);

        assertThat(subscriber.started().toCompletableFuture().isCompletedExceptionally(), is(true));
    }
}
