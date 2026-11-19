package vip.mate.wiki.service;

import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

@Component
public class WikiInferenceAdmission implements AutoCloseable {
    private static final long MAX_BUDGET_NANOS = Duration.ofSeconds(120).toNanos();
    private static final long COOLDOWN_NANOS = Duration.ofSeconds(30).toNanos();
    private static final int MAX_PROVIDERS = 128;
    private final Map<String, Slot> providers = new HashMap<>();
    private final LongSupplier clock;
    private final ThreadPoolExecutor workers;

    public WikiInferenceAdmission() {
        this(System::nanoTime);
    }

    WikiInferenceAdmission(LongSupplier clock) {
        this.clock = clock;
        AtomicInteger sequence = new AtomicInteger();
        workers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS, new SynchronousQueue<>(), task -> {
            Thread worker = new Thread(task, "wiki-inference-" + sequence.incrementAndGet());
            worker.setDaemon(true);
            return worker;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    public enum Status { READY, BUSY, TIMEOUT, CANCELLED, FAILED }

    public record Outcome<T>(Status status, T value) {}

    public <T> Outcome<T> call(String provider, Duration budget, Callable<T> operation) {
        Objects.requireNonNull(budget);
        long nanos = budget.compareTo(Duration.ofSeconds(120)) > 0 ? MAX_BUDGET_NANOS : budget.toNanos();
        return call(provider, clock.getAsLong() + Math.max(0, nanos), operation);
    }

    public <T> Outcome<T> call(String provider, long deadlineNanos, Callable<T> operation) {
        if (provider == null || provider.isBlank()) throw new IllegalArgumentException("Provider is required");
        Objects.requireNonNull(operation);
        long now = clock.getAsLong();
        long remaining = Math.min(MAX_BUDGET_NANOS, deadlineNanos - now);
        if (remaining <= 0) return new Outcome<>(Status.TIMEOUT, null);
        long deadline = now + remaining;
        Slot slot = acquire(provider);
        if (slot == null) return new Outcome<>(Status.BUSY, null);
        FutureTask<T> task = new FutureTask<>(operation);
        try {
            workers.execute(() -> {
                try {
                    task.run();
                } finally {
                    release(slot);
                }
            });
        } catch (RejectedExecutionException e) {
            release(slot);
            finishCaller(slot);
            return new Outcome<>(Status.BUSY, null);
        }
        try {
            remaining = deadline - clock.getAsLong();
            if (remaining <= 0) throw new TimeoutException();
            T value = task.get(remaining, TimeUnit.NANOSECONDS);
            if (deadline - clock.getAsLong() <= 0) throw new TimeoutException();
            return new Outcome<>(Status.READY, value);
        } catch (TimeoutException e) {
            coolDown(slot);
            task.cancel(true);
            return new Outcome<>(Status.TIMEOUT, null);
        } catch (InterruptedException e) {
            coolDown(slot);
            task.cancel(true);
            Thread.currentThread().interrupt();
            return new Outcome<>(Status.CANCELLED, null);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof TimeoutException || e.getCause() instanceof java.net.http.HttpTimeoutException
                    || e.getCause() instanceof java.net.SocketTimeoutException) {
                coolDown(slot);
                return new Outcome<>(Status.TIMEOUT, null);
            }
            return new Outcome<>(Status.FAILED, null);
        } finally {
            finishCaller(slot);
        }
    }

    private synchronized Slot acquire(String provider) {
        long now = clock.getAsLong();
        providers.entrySet().removeIf(entry -> !entry.getValue().active
                && (!entry.getValue().cooling || now - entry.getValue().cooldownUntil >= 0));
        Slot existing = providers.get(provider);
        if (existing != null || providers.size() >= MAX_PROVIDERS) return null;
        Slot slot = new Slot();
        slot.active = true;
        providers.put(provider, slot);
        return slot;
    }

    private synchronized void release(Slot slot) {
        // Future cancellation alone does not mean transport/body processing has stopped.
        slot.workerFinished = true;
        slot.active = !slot.callerFinished;
    }

    private synchronized void finishCaller(Slot slot) {
        slot.callerFinished = true;
        slot.active = !slot.workerFinished;
    }

    private synchronized void coolDown(Slot slot) {
        slot.cooling = true;
        slot.cooldownUntil = clock.getAsLong() + COOLDOWN_NANOS;
    }

    @Override
    @PreDestroy
    public void close() {
        workers.shutdownNow();
    }

    private static final class Slot {
        boolean active;
        boolean workerFinished;
        boolean callerFinished;
        boolean cooling;
        long cooldownUntil;
    }
}
