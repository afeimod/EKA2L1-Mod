package com.github.eka2l1.config;

import com.github.eka2l1.emu.Emulator;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Application-scoped extraction jobs. Jobs never retain a Fragment or Activity. */
public final class TextureExtraction {
    interface Runner {
        long[] extract(int uid, String root, AtomicBoolean cancelled);
    }

    private static final class Holder {
        static final TextureExtraction INSTANCE = new TextureExtraction(
                Executors.newSingleThreadExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "Installed texture extraction");
                    thread.setDaemon(true);
                    return thread;
                }), Emulator::extractInstalledTextures);
    }

    public static TextureExtraction getInstance() {
        return Holder.INSTANCE;
    }

    public static final class Task {
        public final long uid;
        public final String root;
        public final int device;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private volatile boolean finished;
        private volatile long[] result;
        private volatile Throwable failure;

        private Task(long uid, String root, int device) {
            this.uid = uid & 0xFFFFFFFFL;
            this.root = root;
            this.device = device;
        }

        private boolean matches(long uid, String root, int device) {
            return this.uid == (uid & 0xFFFFFFFFL) && this.root.equals(root)
                    && this.device == device;
        }

        public void cancel() {
            cancelled.set(true);
        }

        public boolean isCancellationRequested() {
            return cancelled.get();
        }

        public boolean isFinished() {
            return finished;
        }

        public long[] getResult() {
            long[] snapshot = result;
            return snapshot == null ? null : snapshot.clone();
        }

        public Throwable getFailure() {
            return failure;
        }
    }

    private final Executor executor;
    private final Runner runner;
    private Task current;

    TextureExtraction(Executor executor, Runner runner) {
        this.executor = executor;
        this.runner = runner;
    }

    /** Join matching in-flight work; an explicit new request repeats completed scans. */
    public synchronized Task start(long uid, String root, int device) {
        if (root == null || root.trim().isEmpty()) {
            throw new IllegalArgumentException("A texture output root is required");
        }
        if (current != null && !current.finished) {
            if (current.matches(uid, root, device) && !current.cancelled.get()) return current;
            current.cancel();
        }
        Task task = new Task(uid, root, device);
        current = task;
        try {
            executor.execute(() -> {
                try {
                    // A queued task may have been replaced or cancelled before it starts.
                    if (!task.cancelled.get()) {
                        long[] result = runner.extract((int) task.uid, task.root, task.cancelled);
                        task.result = result == null ? null : result.clone();
                    }
                } catch (Throwable failure) {
                    task.failure = failure;
                } finally {
                    task.finished = true;
                }
            });
        } catch (RuntimeException failure) {
            task.failure = failure;
            task.finished = true;
        }
        return task;
    }

    public synchronized Task find(long uid, String root, int device) {
        return current != null && current.matches(uid, root, device) ? current : null;
    }
}
