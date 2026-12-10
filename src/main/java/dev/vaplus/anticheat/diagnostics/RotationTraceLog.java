package dev.vaplus.anticheat.diagnostics;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Local capture with bounded disk usage per plugin run; no I/O on the packet thread. */
public final class RotationTraceLog implements Consumer<RotationTrace>, AutoCloseable {

    private static final int MAX_TRACES = 20_000;
    private static final int QUEUE_CAPACITY = 256;

    private final Path directory;
    private final Logger logger;
    private final ThreadPoolExecutor worker;
    private final AtomicInteger dropped = new AtomicInteger();
    private volatile boolean stopped;
    private int written;

    public RotationTraceLog(Path directory, Logger logger) {
        this.directory = directory;
        this.logger = logger;
        worker = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(QUEUE_CAPACITY),
                task -> {
                    Thread thread = new Thread(task, "VAPlus-rotation-capture");
                    thread.setDaemon(true);
                    return thread;
                }, (task, executor) -> dropped.incrementAndGet());
    }

    @Override
    public void accept(RotationTrace trace) {
        if (!stopped) {
            worker.execute(() -> write(trace));
        }
    }

    private void write(RotationTrace trace) {
        if (stopped) {
            return;
        }
        try {
            if (written == 0) {
                Files.createDirectories(directory);
            }
            Files.writeString(directory.resolve(trace.session() + ".jsonl"), trace.json() + '\n',
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            if (++written == MAX_TRACES) {
                stopped = true;
                logger.warning("VA+ rotation capture limit reached; recording stops until plugin restart.");
            }
        } catch (IOException | SecurityException exception) {
            stopped = true;
            logger.log(Level.WARNING, "VA+ rotation capture stopped: " + exception.getMessage(), exception);
        }
    }

    @Override
    public void close() {
        worker.shutdown();
        try {
            if (!worker.awaitTermination(2, TimeUnit.SECONDS)) {
                dropped.addAndGet(worker.shutdownNow().size());
            }
        } catch (InterruptedException exception) {
            dropped.addAndGet(worker.shutdownNow().size());
            Thread.currentThread().interrupt();
        }
        if (dropped.get() > 0) {
            logger.warning("VA+ rotation capture lost " + dropped.get() + " queued records; coverage may be incomplete.");
        }
    }
}
