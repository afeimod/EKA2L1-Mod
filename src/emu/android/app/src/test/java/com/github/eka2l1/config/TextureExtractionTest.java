package com.github.eka2l1.config;

import org.junit.Test;

import com.github.eka2l1.emu.Emulator;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class TextureExtractionTest {
    private static final class QueuedExecutor implements Executor {
        final Queue<Runnable> jobs = new ArrayDeque<>();

        @Override
        public void execute(Runnable command) {
            jobs.add(command);
        }

        void drain() {
            while (!jobs.isEmpty()) jobs.remove().run();
        }
    }

    @Test
    public void matchingRequestsJoinOnlyTheirOwnRunningJob() {
        QueuedExecutor executor = new QueuedExecutor();
        AtomicInteger calls = new AtomicInteger();
        TextureExtraction jobs = new TextureExtraction(executor, (uid, root, cancel) -> {
            calls.incrementAndGet();
            return new long[Emulator.TEXTURE_SCAN_RESULT_LENGTH];
        });
        TextureExtraction.Task first = jobs.start(0xF1234567L, "/textures", 2);
        assertSame(first, jobs.start(0xF1234567L, "/textures", 2));
        assertSame(first, jobs.find(0xF1234567L, "/textures", 2));
        assertNull(jobs.find(0xF1234567L, "/other", 2));
        assertNull(jobs.find(0xF1234567L, "/textures", 3));
        assertNull(jobs.find(0xF1234568L, "/textures", 2));
        assertEquals(1, executor.jobs.size());
        executor.drain();
        assertEquals(1, calls.get());
        assertTrue(first.isFinished());
    }

    @Test
    public void replacingQueuedGameNeverInvokesNativeForOldGame() {
        QueuedExecutor executor = new QueuedExecutor();
        AtomicInteger calledUid = new AtomicInteger();
        TextureExtraction jobs = new TextureExtraction(executor, (uid, root, cancel) -> {
            calledUid.set(uid);
            return new long[Emulator.TEXTURE_SCAN_RESULT_LENGTH];
        });
        TextureExtraction.Task old = jobs.start(11, "/textures", 1);
        TextureExtraction.Task current = jobs.start(22, "/textures", 1);
        assertTrue(old.isCancellationRequested());
        executor.drain();
        assertTrue(old.isFinished());
        assertNull(old.getResult());
        assertEquals(22, calledUid.get());
        assertSame(current, jobs.find(22, "/textures", 1));
    }

    @Test
    public void deviceAndRootChangesReplaceWork() {
        QueuedExecutor executor = new QueuedExecutor();
        TextureExtraction jobs = new TextureExtraction(executor, (uid, root, cancel) -> new long[Emulator.TEXTURE_SCAN_RESULT_LENGTH]);
        TextureExtraction.Task oldDevice = jobs.start(11, "/a", 1);
        TextureExtraction.Task newDevice = jobs.start(11, "/a", 2);
        TextureExtraction.Task newRoot = jobs.start(11, "/b", 2);
        assertTrue(oldDevice.isCancellationRequested());
        assertTrue(newDevice.isCancellationRequested());
        assertFalse(newRoot.isCancellationRequested());
        executor.drain();
        assertNull(oldDevice.getResult());
        assertNull(newDevice.getResult());
        assertNotNull(newRoot.getResult());
    }

    @Test
    public void explicitRequestRepeatsFinishedScanAndPreservesUidBits() {
        QueuedExecutor executor = new QueuedExecutor();
        AtomicInteger calls = new AtomicInteger();
        TextureExtraction jobs = new TextureExtraction(executor, (uid, root, cancel) -> {
            assertEquals((int) 0xF1234567L, uid);
            calls.incrementAndGet();
            return new long[Emulator.TEXTURE_SCAN_RESULT_LENGTH];
        });
        TextureExtraction.Task first = jobs.start(0xF1234567L, "/textures", 1);
        executor.drain();
        TextureExtraction.Task second = jobs.start(0xF1234567L, "/textures", 1);
        assertNotSame(first, second);
        executor.drain();
        assertEquals(2, calls.get());
        assertEquals(0xF1234567L, second.uid);
    }

    @Test
    public void cancelledQueuedRequestCanBeRestarted() {
        QueuedExecutor executor = new QueuedExecutor();
        TextureExtraction jobs = new TextureExtraction(executor, (uid, root, cancel) -> new long[Emulator.TEXTURE_SCAN_RESULT_LENGTH]);
        TextureExtraction.Task first = jobs.start(11, "/textures", 1);
        first.cancel();
        TextureExtraction.Task second = jobs.start(11, "/textures", 1);
        assertNotSame(first, second);
        executor.drain();
        assertNull(first.getResult());
        assertNotNull(second.getResult());
    }

    @Test
    public void resultBuffersCannotBeChangedByCallerOrRunner() {
        QueuedExecutor executor = new QueuedExecutor();
        long[] source = new long[Emulator.TEXTURE_SCAN_RESULT_LENGTH];
        source[8] = 9;
        TextureExtraction jobs = new TextureExtraction(executor, (uid, root, cancel) -> source);
        TextureExtraction.Task task = jobs.start(11, "/textures", 1);
        executor.drain();
        source[8] = 0;
        assertEquals(9, task.getResult()[8]);
        long[] exposed = task.getResult();
        exposed[8] = 1;
        assertEquals(9, task.getResult()[8]);
    }

    @Test
    public void extendedResultBuffersArePreservedAndDefensivelyCopied() {
        QueuedExecutor executor = new QueuedExecutor();
        long[] source = new long[Emulator.TEXTURE_SCAN_EXTENDED_LENGTH];
        source[Emulator.TEXTURE_SCAN_FILES_LIMITED] = 3;
        source[Emulator.TEXTURE_SCAN_EXPANDED_BYTES] = 123456789L;
        TextureExtraction jobs = new TextureExtraction(executor, (uid, root, cancel) -> source);
        TextureExtraction.Task task = jobs.start(11, "/textures", 1);
        executor.drain();

        source[Emulator.TEXTURE_SCAN_EXPANDED_BYTES] = 0;
        long[] exposed = task.getResult();
        assertEquals(Emulator.TEXTURE_SCAN_EXTENDED_LENGTH, exposed.length);
        assertEquals(3, exposed[Emulator.TEXTURE_SCAN_FILES_LIMITED]);
        assertEquals(123456789L, exposed[Emulator.TEXTURE_SCAN_EXPANDED_BYTES]);
        exposed[Emulator.TEXTURE_SCAN_FILES_LIMITED] = 0;
        assertEquals(3, task.getResult()[Emulator.TEXTURE_SCAN_FILES_LIMITED]);
    }

    @Test
    public void nativeFailureIsReportedWithoutInventingSuccess() {
        QueuedExecutor executor = new QueuedExecutor();
        TextureExtraction jobs = new TextureExtraction(executor, (uid, root, cancel) -> {
            throw new UnsatisfiedLinkError("missing native core");
        });
        TextureExtraction.Task task = jobs.start(11, "/textures", 1);
        executor.drain();
        assertTrue(task.isFinished());
        assertTrue(task.getFailure() instanceof UnsatisfiedLinkError);
        assertNull(task.getResult());
    }

    @Test
    public void executorRejectionCompletesWithAnError() {
        TextureExtraction jobs = new TextureExtraction(command -> {
            throw new RejectedExecutionException("closed executor");
        }, (uid, root, cancel) -> new long[Emulator.TEXTURE_SCAN_RESULT_LENGTH]);
        TextureExtraction.Task task = jobs.start(11, "/textures", 1);
        assertTrue(task.isFinished());
        assertTrue(task.getFailure() instanceof RejectedExecutionException);
        assertNull(task.getResult());
    }

    @Test
    public void cancellationIsVisibleDuringNativeWorkButDoesNotFinishItEarly() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        CountDownLatch cancelRequested = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<Thread> worker = new AtomicReference<>();
        TextureExtraction jobs = new TextureExtraction(command -> {
            Thread thread = new Thread(() -> {
                try {
                    command.run();
                } finally {
                    finished.countDown();
                }
            });
            worker.set(thread);
            thread.start();
        }, (uid, root, cancel) -> {
            entered.countDown();
            try {
                if (!cancelRequested.await(5, TimeUnit.SECONDS)) throw new AssertionError("cancel timed out");
                assertTrue(cancel.get());
                cancelled.countDown();
                if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("release timed out");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            long[] result = new long[Emulator.TEXTURE_SCAN_RESULT_LENGTH];
            result[0] = 4;
            return result;
        });
        TextureExtraction.Task task = jobs.start(11, "/textures", 1);
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            task.cancel();
            cancelRequested.countDown();
            assertTrue(cancelled.await(5, TimeUnit.SECONDS));
            assertFalse(task.isFinished());
        } finally {
            task.cancel();
            cancelRequested.countDown();
            release.countDown();
            worker.get().join(5000);
        }
        assertTrue(finished.await(1, TimeUnit.SECONDS));
        assertTrue(task.isFinished());
        assertEquals(4, task.getResult()[0]);
    }
}
