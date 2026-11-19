package vip.mate.wiki.service;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.*;

class WikiInferenceAdmissionTest {
    @Test
    void timeSpentBetweenClockReadsCannotExtendAnAbsoluteDeadline() {
        AtomicInteger reads = new AtomicInteger();
        AtomicLong clock = new AtomicLong(Duration.ofMillis(50).toNanos());
        LongSupplier advancingClock = () -> reads.getAndIncrement() == 0 ? 0 : clock.get();
        try (WikiInferenceAdmission admission = new WikiInferenceAdmission(advancingClock)) {
            var result = admission.call("local", Duration.ofMillis(100).toNanos(), () -> {
                clock.set(Duration.ofMillis(120).toNanos());
                return "late";
            });
            assertEquals(WikiInferenceAdmission.Status.TIMEOUT, result.status());
            assertNull(result.value());
        }
    }

    @Test
    void capsVerifyAndIndexAt120SecondsAndRespectsEarlierAbsoluteDeadline() {
        AtomicLong clock = new AtomicLong(System.nanoTime());
        AtomicInteger calls = new AtomicInteger();
        try (WikiInferenceAdmission admission = new WikiInferenceAdmission(clock::get)) {
            assertEquals(WikiInferenceAdmission.Status.TIMEOUT,
                    admission.call("verify", Duration.ofHours(1), () -> {
                        clock.addAndGet(Duration.ofSeconds(121).toNanos());
                        return "late";
                    }).status());
            assertEquals(WikiInferenceAdmission.Status.TIMEOUT,
                    admission.call("index", clock.get() + Duration.ofHours(1).toNanos(), () -> {
                        clock.addAndGet(Duration.ofSeconds(121).toNanos());
                        return "late";
                    }).status());
            assertEquals(WikiInferenceAdmission.Status.TIMEOUT,
                    admission.call("query", clock.get() + Duration.ofMillis(80).toNanos(), () -> {
                        clock.addAndGet(Duration.ofMillis(81).toNanos());
                        return "late";
                    }).status());
            assertEquals(WikiInferenceAdmission.Status.TIMEOUT,
                    admission.call("expired", clock.get() - 1, calls::incrementAndGet).status());
            assertEquals(0, calls.get());
        }
    }

    @Test
    void rejectsAnotherRequestWhileProviderIsActiveWithoutWaiting() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService callers = Executors.newSingleThreadExecutor();
        try (Admission admission = new Admission(System::nanoTime)) {
            Future<Reply> first = callers.submit(() -> admission.call("local", Duration.ofSeconds(2), () -> {
                started.countDown();
                release.await();
                return "first";
            }));
            assertTrue(started.await(1, TimeUnit.SECONDS));
            long start = System.nanoTime();
            assertEquals("BUSY", admission.call("local", Duration.ofSeconds(2), () -> "second").status());
            assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 500);
            assertEquals("READY", admission.call("other", Duration.ofSeconds(1), () -> "other").status());
            release.countDown();
            assertEquals(new Reply("READY", "first"), first.get(1, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            callers.shutdownNow();
        }
    }

    @Test
    void timeoutReturnsControlButKeepsUninterruptibleWorkerAndProviderBounded() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        AtomicLong clock = new AtomicLong(System.nanoTime());
        try (Admission admission = new Admission(clock::get)) {
            long start = System.nanoTime();
            Reply reply = admission.call("local", Duration.ofMillis(70), () -> {
                active.incrementAndGet();
                try {
                    awaitIgnoringInterrupts(release);
                    return "late-body";
                } finally {
                    active.decrementAndGet();
                    finished.countDown();
                }
            });
            assertEquals(new Reply("TIMEOUT", null), reply);
            assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 700);
            assertEquals(1, active.get());
            clock.addAndGet(Duration.ofSeconds(31).toNanos());
            assertEquals("BUSY", admission.call("local", Duration.ofSeconds(1), () -> "overlap").status());
            release.countDown();
            assertTrue(finished.await(1, TimeUnit.SECONDS));
            assertNull(reply.value(), "A late response must not mutate the already returned outcome");
        } finally {
            release.countDown();
        }
    }

    @Test
    void timeoutCooldownLastsThirtyMonotonicSecondsEvenAfterTransportFinishes() throws Exception {
        AtomicLong clock = new AtomicLong(System.nanoTime());
        CountDownLatch finished = new CountDownLatch(1);
        try (Admission admission = new Admission(clock::get)) {
            assertEquals("TIMEOUT", admission.call("local", Duration.ofMillis(50), () -> {
                try {
                    new CountDownLatch(1).await();
                    return "unexpected";
                } finally {
                    finished.countDown();
                }
            }).status());
            assertTrue(finished.await(1, TimeUnit.SECONDS));
            assertEquals("BUSY", admission.call("local", Duration.ofSeconds(1), () -> "early").status());
            clock.addAndGet(Duration.ofSeconds(29).toNanos());
            assertEquals("BUSY", admission.call("local", Duration.ofSeconds(1), () -> "early").status());
            clock.addAndGet(Duration.ofSeconds(2).toNanos());
            assertEquals(new Reply("READY", "ready"),
                    admission.call("local", Duration.ofSeconds(1), () -> "ready"));
        }
    }

    @Test
    void saturationRejectsImmediatelyInsteadOfGrowingWorkersOrQueue() throws Exception {
        CountDownLatch started = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService callers = Executors.newFixedThreadPool(4);
        try (Admission admission = new Admission(System::nanoTime)) {
            List<Future<Reply>> pending = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                String provider = "provider-" + i;
                pending.add(callers.submit(() -> admission.call(provider, Duration.ofSeconds(3), () -> {
                    started.countDown();
                    awaitIgnoringInterrupts(release);
                    return "done";
                })));
            }
            assertTrue(started.await(1, TimeUnit.SECONDS));
            for (int i = 0; i < 20; i++) {
                assertEquals("BUSY", admission.call("excess-" + i, Duration.ofSeconds(1), () -> "not-run").status());
            }
            release.countDown();
            for (Future<Reply> result : pending) assertEquals("READY", result.get(1, TimeUnit.SECONDS).status());
        } finally {
            release.countDown();
            callers.shutdownNow();
        }
    }

    @Test
    void cancellationAndProviderErrorsNeverPublishPartialOrRawResponses() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        AtomicLong clock = new AtomicLong(System.nanoTime());
        try (Admission admission = new Admission(clock::get)) {
            assertEquals(new Reply("FAILED", null), admission.call("error", Duration.ofSeconds(1),
                    () -> { throw new IllegalStateException("synthetic-secret-upstream-body"); }));
            CompletableFuture<Reply> outcome = new CompletableFuture<>();
            Thread caller = new Thread(() -> outcome.complete(admission.call("cancel", Duration.ofSeconds(5), () -> {
                started.countDown();
                new CountDownLatch(1).await();
                return "unreachable";
            })));
            caller.start();
            assertTrue(started.await(1, TimeUnit.SECONDS));
            caller.interrupt();
            assertEquals(new Reply("CANCELLED", null), outcome.get(1, TimeUnit.SECONDS));
            caller.join(1000);
            assertFalse(caller.isAlive());
            assertTrue(caller.isInterrupted());
        }
    }

    private static void awaitIgnoringInterrupts(CountDownLatch latch) {
        boolean done = false;
        while (!done) {
            try {
                latch.await();
                done = true;
            } catch (InterruptedException ignored) {
                // Simulate a transport that does not honor client cancellation.
            }
        }
    }

    private record Reply(String status, Object value) {}

    private static final class Admission implements AutoCloseable {
        private final WikiInferenceAdmission delegate;

        Admission(LongSupplier clock) {
            delegate = new WikiInferenceAdmission(clock);
        }

        Reply call(String provider, Duration budget, Callable<?> operation) {
            var result = delegate.call(provider, budget, operation);
            return new Reply(result.status().name(), result.value());
        }

        public void close() {
            delegate.close();
        }
    }
}
