package dev.reviewroom;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class ModelCalls {
    static final int CONCURRENCY = 4;

    private final long timeoutNanos;
    private final ThreadPoolExecutor calls = new ThreadPoolExecutor(CONCURRENCY, CONCURRENCY,
            0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(CONCURRENCY));

    ModelCalls(@Value("${review.model.timeout-ms}") long timeoutMs) {
        if (timeoutMs < 1) throw new IllegalArgumentException("ROOM_MODEL_TIMEOUT_MS must be positive");
        timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    }

    <T> T call(Callable<T> operation) throws InterruptedException, ExecutionException, TimeoutException {
        long started = System.nanoTime();
        var task = new FutureTask<T>(() -> {
            T result = operation.call();
            if (System.nanoTime() - started >= timeoutNanos) throw new TimeoutException();
            return result;
        });
        calls.execute(task);
        try {
            return task.get(timeoutNanos - (System.nanoTime() - started), TimeUnit.NANOSECONDS);
        } finally {
            if (!task.isDone()) task.cancel(true);
            calls.remove(task);
        }
    }

    @PreDestroy
    void stop() {
        calls.shutdownNow();
    }
}
