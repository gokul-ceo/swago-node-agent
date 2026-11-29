package com.tango.nodeagent.ui;

import java.io.PrintStream;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class StartupProgress implements AutoCloseable {

    private static final String[] FRAMES = {"|", "/", "-", "\\"};

    private final PrintStream out;
    private final boolean interactive;
    private final ScheduledExecutorService scheduler;
    private final Object lock = new Object();
    private final AtomicInteger frameIndex = new AtomicInteger(0);

    private ScheduledFuture<?> activeTask;
    private String currentMessage;
    private int lastLineLength;

    public StartupProgress(boolean debugMode) {
        this(System.out, System.console() != null && !debugMode);
    }

    public StartupProgress(PrintStream out, boolean interactive) {
        this.out = out;
        this.interactive = interactive;
        this.scheduler = interactive
                ? Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "startup-spinner");
                    t.setDaemon(true);
                    return t;
                })
                : null;
    }

    public void header(String version) {
        synchronized (lock) {
            out.println("swago-gpu-agent v" + version);
            out.println();
            out.flush();
        }
    }

    public void startStep(String message) {
        synchronized (lock) {
            cancelActiveTaskLocked();
            this.currentMessage = message;
            if (interactive && scheduler != null) {
                frameIndex.set(0);
                renderSpinnerLineLocked();
                activeTask = scheduler.scheduleAtFixedRate(this::tick, 90, 90, TimeUnit.MILLISECONDS);
            } else {
                out.println("[..] " + message);
                out.flush();
            }
        }
    }

    public void updateStep(String message) {
        synchronized (lock) {
            this.currentMessage = message;
            if (interactive && activeTask != null) {
                renderSpinnerLineLocked();
            } else {
                out.println("[..] " + message);
                out.flush();
            }
        }
    }

    public void succeed(String message) {
        synchronized (lock) {
            clearSpinnerLineLocked();
            out.println("[ok] " + message);
            out.flush();
        }
    }

    public void fail(String message) {
        synchronized (lock) {
            clearSpinnerLineLocked();
            out.println("[!!] " + message);
            out.flush();
        }
    }

    public void info(String message) {
        synchronized (lock) {
            clearSpinnerLineLocked();
            out.println("[..] " + message);
            out.flush();
        }
    }

    public void clearActive() {
        synchronized (lock) {
            clearSpinnerLineLocked();
        }
    }

    private void tick() {
        synchronized (lock) {
            if (currentMessage == null || activeTask == null) {
                return;
            }
            frameIndex.incrementAndGet();
            renderSpinnerLineLocked();
        }
    }

    private void renderSpinnerLineLocked() {
        String frame = FRAMES[Math.floorMod(frameIndex.get(), FRAMES.length)];
        String line = "[" + frame + "] " + currentMessage;
        int pad = Math.max(0, lastLineLength - line.length());
        out.print("\r" + line + " ".repeat(pad));
        out.flush();
        lastLineLength = line.length();
    }

    private void clearSpinnerLineLocked() {
        cancelActiveTaskLocked();
        if (interactive && lastLineLength > 0) {
            out.print("\r" + " ".repeat(lastLineLength) + "\r");
            out.flush();
            lastLineLength = 0;
        }
        currentMessage = null;
    }

    private void cancelActiveTaskLocked() {
        if (activeTask != null) {
            activeTask.cancel(false);
            activeTask = null;
        }
    }

    @Override
    public void close() {
        synchronized (lock) {
            clearSpinnerLineLocked();
        }
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }
}
