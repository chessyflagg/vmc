package io.wasteland.progression.travel;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Bounded, non-generating async loader for already generated chunks (P3 rev4 travel UX).
 *
 * Pure Java and independently testable. The Bukkit adapter used by
 * {@link NativeTravelCouponService} MUST implement {@link Backend#loadExistingGenerated} with
 * Paper's {@code World#getChunkAtAsync(x, z, false, false, callback)} and MUST NOT call any
 * synchronous chunk load/generation or persistent force-load API.
 *
 * Guarantees:
 * - every requested key is first checked with {@link Backend#isExistingGenerated}; a key that is
 *   not an existing generated chunk is rejected without ever invoking the load backend;
 * - at most {@code maxConcurrent} backend loads run globally; each request loads its keys one at a
 *   time, so one request cannot monopolise or spike the queue;
 * - cancellation removes queued work and suppresses callbacks; an already submitted Paper load
 *   cannot be aborted, so its concurrency slot is held until Paper reports completion and is then
 *   released without invoking the cancelled callback;
 * - close() cancels queued requests and suppresses all future callbacks.
 */
public final class ChunkLoadCoordinator implements AutoCloseable {
    public static final int DEFAULT_MAX_CONCURRENT = 2;
    public static final int DEFAULT_MAX_KEYS_PER_REQUEST = 12;
    public static final int DEFAULT_MAX_PENDING_JOBS = 32;

    public record ChunkKey(String world, int x, int z) {
        public ChunkKey {
            if (world == null || world.isBlank()) throw new IllegalArgumentException("world");
        }
    }

    public enum Outcome {
        LOADED,
        NOT_GENERATED,
        LOAD_FAILED,
        CANCELLED,
        CLOSED,
        LIMIT_EXCEEDED,
        BUSY
    }

    public record Result(Outcome outcome, ChunkKey failedKey) {
        public Result {
            Objects.requireNonNull(outcome, "outcome");
        }

        public boolean ok() {
            return outcome == Outcome.LOADED;
        }

        static Result of(Outcome outcome) {
            return new Result(outcome, null);
        }

        static Result failed(Outcome outcome, ChunkKey key) {
            return new Result(outcome, key);
        }
    }

    public interface Backend {
        /** True when the chunk is currently loaded. Must be cheap and main-thread safe. */
        boolean isLoaded(ChunkKey key);

        /**
         * True ONLY when the chunk already exists on disk in a complete generated state. The
         * caller uses this to guarantee that no new terrain is generated.
         */
        boolean isExistingGenerated(ChunkKey key);

        /**
         * Request an asynchronous load of an existing generated chunk with generation disabled.
         * The callback must be invoked exactly once on the server primary thread with true only
         * when the chunk is loaded; implementations must never synchronously load or generate.
         */
        void loadExistingGenerated(ChunkKey key, Consumer<Boolean> onPrimaryThread);
    }

    public interface Task {
        void cancel();

        boolean isCancelled();

        boolean isDone();
    }

    private final Backend backend;
    private final int maxConcurrent;
    private final int maxKeysPerRequest;
    private final int maxPendingJobs;
    private final ArrayDeque<Job> pending = new ArrayDeque<>();
    private int active;
    private boolean closed;

    public ChunkLoadCoordinator(Backend backend, int maxConcurrent, int maxKeysPerRequest, int maxPendingJobs) {
        this.backend = Objects.requireNonNull(backend, "backend");
        if (maxConcurrent < 1) throw new IllegalArgumentException("maxConcurrent");
        if (maxKeysPerRequest < 1) throw new IllegalArgumentException("maxKeysPerRequest");
        if (maxPendingJobs < 1) throw new IllegalArgumentException("maxPendingJobs");
        this.maxConcurrent = maxConcurrent;
        this.maxKeysPerRequest = maxKeysPerRequest;
        this.maxPendingJobs = maxPendingJobs;
    }

    public Task request(List<ChunkKey> rawKeys, Consumer<Result> callback) {
        Objects.requireNonNull(callback, "callback");
        if (closed) {
            return completed(Result.of(Outcome.CLOSED), callback);
        }
        if (rawKeys == null || rawKeys.isEmpty()) {
            return completed(Result.of(Outcome.LOADED), callback);
        }
        LinkedHashMap<ChunkKey, Boolean> unique = new LinkedHashMap<>();
        for (ChunkKey key : rawKeys) {
            if (key == null) throw new IllegalArgumentException("null chunk key");
            unique.putIfAbsent(key, Boolean.TRUE);
        }
        if (unique.size() > maxKeysPerRequest) {
            return completed(Result.failed(Outcome.LIMIT_EXCEEDED, null), callback);
        }
        // Fail closed before starting any load if any requested chunk is not already generated.
        List<ChunkKey> unloaded = new ArrayList<>();
        for (ChunkKey key : unique.keySet()) {
            if (!backend.isExistingGenerated(key)) {
                return completed(Result.failed(Outcome.NOT_GENERATED, key), callback);
            }
            if (!backend.isLoaded(key)) unloaded.add(key);
        }
        if (unloaded.isEmpty()) {
            return completed(Result.of(Outcome.LOADED), callback);
        }
        if (pending.size() >= maxPendingJobs) {
            return completed(Result.of(Outcome.BUSY), callback);
        }
        Job job = new Job(unloaded, callback);
        pending.addLast(job);
        dispatch();
        return job;
    }

    public int activeLoads() {
        return active;
    }

    public int pendingJobs() {
        return pending.size();
    }

    public int maxConcurrent() {
        return maxConcurrent;
    }

    public boolean isClosed() {
        return closed;
    }

    private Task completed(Result result, Consumer<Result> callback) {
        DoneTask done = new DoneTask();
        callback.accept(result);
        return done;
    }

    private void dispatch() {
        while (!closed && active < maxConcurrent && !pending.isEmpty()) {
            Job next = pending.pollFirst();
            if (next == null) return;
            if (next.cancelled || next.completed) continue;
            next.started = true;
            loadNext(next);
        }
    }

    private void loadNext(Job job) {
        if (closed || job.cancelled || job.completed) {
            job.completeSilently();
            return;
        }
        while (job.nextIndex < job.keys.size()) {
            ChunkKey next = job.keys.get(job.nextIndex);
            if (backend.isExistingGenerated(next) && backend.isLoaded(next)) {
                job.nextIndex++;
                continue;
            }
            break;
        }
        if (job.nextIndex >= job.keys.size()) {
            finish(job, Result.of(Outcome.LOADED));
            return;
        }
        ChunkKey key = job.keys.get(job.nextIndex++);
        if (!backend.isExistingGenerated(key)) {
            finish(job, Result.failed(Outcome.NOT_GENERATED, key));
            return;
        }
        job.current = key;
        job.waiting = true;
        active++;
        inFlight.add(job);
        try {
            backend.loadExistingGenerated(key, ok -> onLoadCompleted(job, key, Boolean.TRUE.equals(ok)));
        } catch (RuntimeException | LinkageError ex) {
            onLoadCompleted(job, key, false);
        }
    }

    private void onLoadCompleted(Job job, ChunkKey key, boolean ok) {
        if (!job.waiting || !key.equals(job.current)) return;
        job.waiting = false;
        job.current = null;
        inFlight.remove(job);
        if (active > 0) active--;
        if (closed || job.cancelled || job.completed) {
            job.completeSilently();
            dispatch();
            return;
        }
        if (!ok) {
            finish(job, Result.failed(Outcome.LOAD_FAILED, key));
            dispatch();
            return;
        }
        if (job.nextIndex < job.keys.size()) {
            loadNext(job);
        } else {
            finish(job, Result.of(Outcome.LOADED));
        }
        dispatch();
    }

    private void finish(Job job, Result result) {
        if (job.completed || job.cancelled) return;
        job.completed = true;
        job.callback.accept(result);
    }

    private void cancel(Job job) {
        if (job.completed || job.cancelled) return;
        job.cancelled = true;
        if (!job.started) {
            pending.remove(job);
            job.completed = true;
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        for (Job job : pending) {
            job.cancelled = true;
            job.completed = true;
        }
        pending.clear();
        // Running jobs are marked cancelled; their backend callback will only release the slot.
        for (Job job : inFlight) {
            job.cancelled = true;
        }
    }

    private final java.util.Set<Job> inFlight = new java.util.HashSet<>();

    private final class Job implements Task {
        final List<ChunkKey> keys;
        final Consumer<Result> callback;
        int nextIndex;
        boolean started;
        boolean waiting;
        boolean cancelled;
        boolean completed;
        ChunkKey current;

        Job(List<ChunkKey> keys, Consumer<Result> callback) {
            this.keys = List.copyOf(keys);
            this.callback = callback;
        }

        @Override
        public void cancel() {
            ChunkLoadCoordinator.this.cancel(this);
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public boolean isDone() {
            return completed || cancelled;
        }

        void completeSilently() {
            completed = true;
        }
    }

    private static final class DoneTask implements Task {
        @Override
        public void cancel() {
        }

        @Override
        public boolean isCancelled() {
            return false;
        }

        @Override
        public boolean isDone() {
            return true;
        }
    }
}
