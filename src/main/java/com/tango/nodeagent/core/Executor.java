package com.tango.nodeagent.core;

import com.tango.nodeagent.ports.RuntimeAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

public final class Executor implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(Executor.class);

    private final int maxConcurrency;
    private final Semaphore slots;
    private final RuntimeAdapter runtimeAdapter;
    private final Function<String, String> modelResolver;
    private final Protocol.MessageSender sender;
    private final Runnable onDrainedIdle;
    private final ExecutorService workers;
    private final ConcurrentHashMap<String, RunningTask> inFlight = new ConcurrentHashMap<>();
    private final AtomicBoolean draining = new AtomicBoolean(false);
    private final AtomicBoolean disconnectWhenIdle = new AtomicBoolean(false);

    public Executor(
            int maxConcurrency,
            RuntimeAdapter runtimeAdapter,
            Function<String, String> modelResolver,
            Protocol.MessageSender sender
    ) {
        this(maxConcurrency, runtimeAdapter, modelResolver, sender, null);
    }

    public Executor(
            int maxConcurrency,
            RuntimeAdapter runtimeAdapter,
            Function<String, String> modelResolver,
            Protocol.MessageSender sender,
            Runnable onDrainedIdle
    ) {
        this.maxConcurrency = maxConcurrency;
        this.slots = new Semaphore(maxConcurrency, true);
        this.runtimeAdapter = runtimeAdapter;
        this.modelResolver = modelResolver;
        this.sender = sender;
        this.onDrainedIdle = onDrainedIdle;
        this.workers = Executors.newVirtualThreadPerTaskExecutor();
    }

    public int maxConcurrency() {
        return maxConcurrency;
    }

    public int activeRequests() {
        return inFlight.size();
    }

    public String state() {
        return draining.get() ? "DRAINING" : "SERVING";
    }

    public void startDrain(boolean disconnectWhenIdle) {
        this.draining.set(true);
        this.disconnectWhenIdle.set(disconnectWhenIdle);
        if (disconnectWhenIdle && inFlight.isEmpty() && onDrainedIdle != null) {
            onDrainedIdle.run();
        }
    }

    public void submit(String attemptId, Protocol.RunPayload request) {
        if (attemptId == null || attemptId.isBlank()) {
            LOG.warn("Ignoring run with missing envelope id");
            return;
        }
        if (draining.get()) {
            sender.send(Protocol.envelope("reject", attemptId, new Protocol.RejectPayload("DRAINING")));
            return;
        }
        if (request == null || request.model() == null || request.model().isBlank()) {
            sender.send(Protocol.envelope("error", attemptId, new Protocol.ErrorPayload("BAD_REQUEST", "model is required", false)));
            return;
        }
        if (!slots.tryAcquire()) {
            LOG.warn("Rejecting attempt {} - BUSY ({}/{})", attemptId, activeRequests(), maxConcurrency);
            sender.send(Protocol.envelope("reject", attemptId, new Protocol.RejectPayload("BUSY")));
            return;
        }

        RunningTask task = new RunningTask(attemptId);
        if (inFlight.putIfAbsent(attemptId, task) != null) {
            slots.release();
            sender.send(Protocol.envelope("error", attemptId, new Protocol.ErrorPayload("BAD_REQUEST", "duplicate active attempt id: " + attemptId, false)));
            return;
        }

        Future<?> future = workers.submit(() -> runTask(attemptId, request, task));
        task.setFuture(future);
    }

    public boolean cancel(String attemptId) {
        if (attemptId == null) {
            return false;
        }
        RunningTask task = inFlight.get(attemptId);
        if (task == null) {
            LOG.debug("Cancel ignored for unknown/completed attempt {}", attemptId);
            return false;
        }
        LOG.info("Cancelling attempt {}", attemptId);
        task.cancel();
        return true;
    }

    public void cancelAll() {
        for (RunningTask task : inFlight.values()) {
            task.cancel();
        }
    }

    private void runTask(String attemptId, Protocol.RunPayload request, RunningTask task) {
        long startNanos = System.nanoTime();
        String runtimeRef = modelResolver.apply(request.model());
        AtomicInteger seq = new AtomicInteger(0);

        Map<String, Object> params = request.params();
        Integer maxTokens = params != null && params.get("max_tokens") instanceof Number n ? n.intValue() : null;
        Double temperature = params != null && params.get("temperature") instanceof Number n ? n.doubleValue() : null;

        LOG.info("Starting attempt {} (request_id={}, model='{}', runtimeRef='{}')",
                attemptId, request.requestId(), request.model(), runtimeRef);

        try {
            RuntimeAdapter.InferenceInput input = new RuntimeAdapter.InferenceInput(
                    attemptId,
                    runtimeRef,
                    request.messages() != null ? request.messages() : List.of(),
                    null,
                    true,
                    maxTokens,
                    temperature,
                    params
            );

            RuntimeAdapter.InferenceOutput output = runtimeAdapter.infer(
                    input,
                    delta -> {
                        if (!task.isCancelled()) {
                            sender.send(Protocol.envelope("chunk", attemptId, new Protocol.ChunkPayload(seq.getAndIncrement(), delta)));
                        }
                    },
                    task
            );

            if (task.isCancelled()) {
                sender.send(Protocol.envelope("done", attemptId, new Protocol.DonePayload("cancelled", new Protocol.Usage(output != null ? output.promptTokens() : null, null), null)));
                return;
            }

            if (seq.get() == 0 && output.content() != null && !output.content().isEmpty()) {
                sender.send(Protocol.envelope("chunk", attemptId, new Protocol.ChunkPayload(seq.getAndIncrement(), output.content())));
            }

            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            sender.send(Protocol.envelope("done", attemptId, new Protocol.DonePayload(
                    output.finishReason() != null ? output.finishReason() : "stop",
                    new Protocol.Usage(output.promptTokens(), output.completionTokens()),
                    new Protocol.Timings(0L, 0L, durationMs)
            )));
            LOG.info("Completed attempt {} in {} ms (tokens_in={}, tokens_out={})",
                    attemptId, durationMs, output.promptTokens(), output.completionTokens());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sender.send(Protocol.envelope("done", attemptId, new Protocol.DonePayload("cancelled", new Protocol.Usage(null, null), null)));
            LOG.info("Attempt {} cancelled", attemptId);
        } catch (RuntimeAdapter.RuntimeAdapterException e) {
            if (task.isCancelled()) {
                sender.send(Protocol.envelope("done", attemptId, new Protocol.DonePayload("cancelled", new Protocol.Usage(null, null), null)));
            } else {
                String msg = e.getMessage() != null ? e.getMessage() : "runtime failure";
                String kind = msg.toLowerCase(Locale.ROOT).contains("out of memory") ? "OUT_OF_MEMORY" : "RUNTIME_ERROR";
                LOG.error("Attempt {} failed ({}): {}", attemptId, kind, msg);
                sender.send(Protocol.envelope("error", attemptId, new Protocol.ErrorPayload(kind, msg, true)));
            }
        } catch (Exception e) {
            LOG.error("Unexpected error in attempt {}: {}", attemptId, e.getMessage(), e);
            sender.send(Protocol.envelope("error", attemptId, new Protocol.ErrorPayload("INTERNAL_ERROR", e.getMessage(), true)));
        } finally {
            inFlight.remove(attemptId, task);
            slots.release();
            if (draining.get() && disconnectWhenIdle.get() && inFlight.isEmpty() && onDrainedIdle != null) {
                onDrainedIdle.run();
            }
        }
    }

    @Override
    public void close() {
        cancelAll();
        workers.shutdownNow();
        try {
            workers.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class RunningTask implements RuntimeAdapter.CancellationToken {
        private final String attemptId;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final CopyOnWriteArrayList<Runnable> callbacks = new CopyOnWriteArrayList<>();
        private volatile Future<?> future;

        RunningTask(String attemptId) {
            this.attemptId = attemptId;
        }

        void setFuture(Future<?> future) {
            this.future = future;
            if (cancelled.get() && future != null) {
                future.cancel(true);
            }
        }

        void cancel() {
            if (cancelled.compareAndSet(false, true)) {
                for (Runnable cb : callbacks) {
                    try {
                        cb.run();
                    } catch (Exception ignored) {
                    }
                }
                Future<?> f = this.future;
                if (f != null) {
                    f.cancel(true);
                }
            }
        }

        @Override
        public boolean isCancelled() {
            return cancelled.get();
        }

        @Override
        public void onCancel(Runnable callback) {
            if (callback == null) {
                return;
            }
            callbacks.add(callback);
            if (cancelled.get()) {
                try {
                    callback.run();
                } catch (Exception ignored) {
                }
            }
        }
    }
}
