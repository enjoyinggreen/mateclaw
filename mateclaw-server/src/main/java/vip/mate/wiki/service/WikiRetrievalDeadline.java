package vip.mate.wiki.service;

import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.plugin.*;
import org.apache.ibatis.session.ResultHandler;
import java.sql.Connection;
import java.sql.Statement;

import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@Component
@Intercepts({
        @Signature(type = StatementHandler.class, method = "prepare", args = {Connection.class, Integer.class}),
        @Signature(type = StatementHandler.class, method = "query", args = {Statement.class, ResultHandler.class})
})
public class WikiRetrievalDeadline implements AutoCloseable, Interceptor {
    private static final ThreadLocal<Scope> ACTIVE = new ThreadLocal<>();
    private final ThreadPoolExecutor cancellationWorkers;

    public WikiRetrievalDeadline() {
        AtomicInteger sequence = new AtomicInteger();
        cancellationWorkers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, new SynchronousQueue<>(), task -> {
            Thread worker = new Thread(task, "wiki-jdbc-cancel-" + sequence.incrementAndGet());
            worker.setDaemon(true);
            return worker;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    @Override
    public Object intercept(Invocation invocation) throws Throwable {
        Scope scope = ACTIVE.get();
        if (scope == null) return invocation.proceed();
        scope.check();
        if ("prepare".equals(invocation.getMethod().getName())) {
            int seconds = timeoutSeconds(scope);
            Integer existing = (Integer) invocation.getArgs()[1];
            invocation.getArgs()[1] = existing != null && existing > 0 ? Math.min(existing, seconds) : seconds;
            Statement statement = (Statement) invocation.proceed();
            scope.statements.add(statement);
            if (scope.cancelled.get() || scope.remainingNanos() <= 0) cancelStatement(statement);
            scope.check();
            int configured = statement.getQueryTimeout();
            statement.setQueryTimeout(configured > 0 ? Math.min(configured, timeoutSeconds(scope)) : timeoutSeconds(scope));
            scope.check();
            return statement;
        }
        Statement statement = (Statement) invocation.getArgs()[0];
        try {
            scope.check();
            Object result = invocation.proceed();
            scope.check();
            return result;
        } finally {
            scope.statements.remove(statement);
        }
    }

    private static int timeoutSeconds(Scope scope) {
        scope.check();
        return (int) Math.max(1, (scope.remainingNanos() + TimeUnit.SECONDS.toNanos(1) - 1)
                / TimeUnit.SECONDS.toNanos(1));
    }

    private void cancelStatement(Statement statement) {
        try {
            cancellationWorkers.execute(() -> {
                try {
                    statement.cancel();
                } catch (java.sql.SQLException ignored) {
                    // Closed statements need no cancellation; never log JDBC exception bodies.
                }
            });
        } catch (RejectedExecutionException ignored) {
            // A stalled cancellation must not grow a queue or delay the caller's response.
        }
    }

    public Binding bind(Scope scope) {
        Scope previous = ACTIVE.get();
        ACTIVE.set(scope);
        return new Binding(previous);
    }

    public static final class Binding implements AutoCloseable {
        private final Scope previous;

        private Binding(Scope previous) {
            this.previous = previous;
        }

        public void close() {
            if (previous == null) ACTIVE.remove();
            else ACTIVE.set(previous);
        }
    }

    public Scope start(long deadlineNanos) {
        return new Scope(this, deadlineNanos);
    }

    public static final class Scope {
        private final long deadlineNanos;
        private final WikiRetrievalDeadline owner;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final Set<Statement> statements = ConcurrentHashMap.newKeySet();
        private volatile String stage = "access";
        private volatile Long kbId;

        private Scope(WikiRetrievalDeadline owner, long deadlineNanos) {
            this.owner = owner;
            this.deadlineNanos = deadlineNanos;
        }

        void stage(String stage, Long authorizedKbId) {
            this.stage = stage;
            this.kbId = authorizedKbId;
        }

        String stage() { return stage; }
        Long kbId() { return kbId; }

        public long remainingNanos() {
            return deadlineNanos - System.nanoTime();
        }

        public void check() {
            if (cancelled.get() || Thread.currentThread().isInterrupted() || remainingNanos() <= 0) {
                throw new Expired();
            }
        }

        public void cancel() {
            cancelled.set(true);
            statements.forEach(owner::cancelStatement);
        }
    }

    public static final class Expired extends RuntimeException {
        Expired() {
            super("Retrieval deadline exceeded", null, false, false);
        }
    }

    @Override
    @PreDestroy
    public void close() {
        cancellationWorkers.shutdownNow();
    }
}
