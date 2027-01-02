/*
 *   Copyright 2027 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.util;

import java.io.IOException;
import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.HttpResponse.BodySubscriber;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

/**
 * Bounds the body of an HTTP response in size and time (saiku#2796). The timeout of a {@code
 * HttpRequest} ends with the response headers, so without this a server can send without end or stop
 * in the middle and hold the thread.
 */
public final class LimitedBody {

    /** Far more than any answer of an LLM provider. */
    public static final int LLM_MAX_BYTES = 4_000_000;

    private LimitedBody() {}

    public static BodyHandler<String> string(long maxBytes, Duration timeout) {
        return of(BodyHandlers.ofString(StandardCharsets.UTF_8), maxBytes, timeout);
    }

    /** {@code handler} gets an {@link IOException} once the body is too long or takes too long. */
    public static <T> BodyHandler<T> of(BodyHandler<T> handler, long maxBytes, Duration timeout) {
        return info -> new Limited<>(handler.apply(info), maxBytes, timeout);
    }

    private static final class Limited<T> implements BodySubscriber<T> {
        private final BodySubscriber<T> target;
        private final long maxBytes;
        private final Duration timeout;
        private final CompletableFuture<Void> end = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private long received;
        private boolean done;

        Limited(BodySubscriber<T> target, long maxBytes, Duration timeout) {
            this.target = target;
            this.maxBytes = maxBytes;
            this.timeout = timeout;
        }

        @Override
        public CompletionStage<T> getBody() {
            return target.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            end.orTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS).whenComplete((ok, late) -> {
                if (late != null) {
                    abort("response took longer than " + timeout.toMillis() + " ms");
                }
            });
            target.onSubscribe(s);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            long size = buffers.stream().mapToLong(ByteBuffer::remaining).sum();
            synchronized (this) {
                if (done) {
                    return;
                }
                received += size;
                if (received <= maxBytes) {
                    target.onNext(buffers);
                    return;
                }
            }
            abort("response exceeds " + maxBytes + " bytes");
        }

        private void abort(String reason) {
            if (finish()) {
                subscription.cancel();
                target.onError(new IOException(reason));
            }
        }

        private synchronized boolean finish() {
            boolean first = !done;
            done = true;
            end.complete(null);
            return first;
        }

        @Override
        public void onError(Throwable t) {
            if (finish()) {
                target.onError(t);
            }
        }

        @Override
        public void onComplete() {
            if (finish()) {
                target.onComplete();
            }
        }
    }
}
