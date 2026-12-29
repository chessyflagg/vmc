package io.wasteland.progression.season;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Pure-Java durable canonical ASCII store modeled after P2AReceiptLedger.
 * - Exclusive OS FileLock (<file>.lock)
 * - Strict char-level printable ASCII + LF check before encoding (never silently replaces with '?')
 * - Trailing SHA256|<64-hex>\n integrity framing
 * - Pre-write external modification detection
 * - Atomic persist: CREATE_NEW temp -> FileChannel.force(true) -> ATOMIC_MOVE -> dirSync
 * - Sticky fault state on any persist failure
 */
public final class DurableCanonicalStore implements AutoCloseable {

    public static final int MAX_FILE_BYTES = 32 << 20;
    public static final String LOCK_SUFFIX = ".lock";
    public static final String TEMP_SUFFIX = ".tmp";
    private static final Pattern HEX64 = Pattern.compile("[0-9a-f]{64}");
    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");

    public enum Reason { ALREADY_EXISTS, MISSING, CORRUPT, LOCKED, TOO_LARGE, IO, INVALID_PATH }
    public enum DirectorySync { UNKNOWN, SYNCED, UNSUPPORTED }
    public enum InjectPoint { NONE, BEFORE_TMP_WRITE, BEFORE_ATOMIC_MOVE, AFTER_ATOMIC_MOVE_BEFORE_DIR_SYNC }

    @FunctionalInterface
    public interface FaultHook {
        void onStep(InjectPoint point, Path file) throws IOException;
        FaultHook NOOP = (p, f) -> {};
    }

    public static final class StoreException extends IOException {
        private final Reason reason;
        public StoreException(Reason reason, String message) { super(message); this.reason = reason; }
        public StoreException(Reason reason, String message, Throwable cause) { super(message, cause); this.reason = reason; }
        public Reason reason() { return reason; }
    }

    public static final class StoreFaultException extends IllegalStateException {
        public StoreFaultException(String message) { super(message); }
        public StoreFaultException(String message, Throwable cause) { super(message, cause); }
    }

    private final Path file;
    private final Path directory;
    private final Path temp;
    private final FileChannel lockChannel;
    private final FileLock fileLock;
    private byte[] lastKnownDiskBytes;
    private String fault;
    private boolean closed;
    private DirectorySync directorySync = DirectorySync.UNKNOWN;
    private volatile FaultHook faultHook = FaultHook.NOOP;

    private DurableCanonicalStore(Path file, FileChannel lockChannel, FileLock fileLock, byte[] initialDiskBytes) {
        this.file = file;
        this.directory = file.getParent();
        this.temp = directory.resolve(file.getFileName().toString() + TEMP_SUFFIX);
        this.lockChannel = lockChannel;
        this.fileLock = fileLock;
        this.lastKnownDiskBytes = initialDiskBytes;
    }

    public static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String sha256File(Path path) throws IOException {
        return sha256Hex(Files.readAllBytes(path));
    }

    public static byte[] frameCanonicalBody(String bodyAscii) {
        Objects.requireNonNull(bodyAscii, "bodyAscii");
        if (!bodyAscii.endsWith("\n")) {
            throw new IllegalArgumentException("canonical body must end with LF");
        }
        for (int i = 0; i < bodyAscii.length(); i++) {
            char c = bodyAscii.charAt(i);
            if (c != '\n' && (c < 0x20 || c > 0x7E)) {
                throw new IllegalArgumentException("non-printable or non-ASCII char at index " + i + ": U+"
                        + Integer.toHexString(c).toUpperCase(Locale.ROOT));
            }
        }
        byte[] body = bodyAscii.getBytes(StandardCharsets.US_ASCII);
        byte[] tail = ("SHA256|" + sha256Hex(body) + "\n").getBytes(StandardCharsets.US_ASCII);
        byte[] out = Arrays.copyOf(body, body.length + tail.length);
        System.arraycopy(tail, 0, out, body.length, tail.length);
        return out;
    }

    public static String verifyAndExtractBody(byte[] raw) throws StoreException {
        try {
            if (raw.length < 16 || raw[raw.length - 1] != '\n') {
                throw new IllegalArgumentException("truncated or missing trailing LF");
            }
            for (byte b : raw) {
                if (b != '\n' && (b < 0x20 || b > 0x7E)) {
                    throw new IllegalArgumentException("non-printable or non-ASCII byte");
                }
            }
            int prevNl = -1;
            for (int i = raw.length - 2; i >= 0; i--) {
                if (raw[i] == '\n') {
                    prevNl = i;
                    break;
                }
            }
            if (prevNl < 0) {
                throw new IllegalArgumentException("missing checksum line");
            }
            String tail = new String(raw, prevNl + 1, raw.length - prevNl - 2, StandardCharsets.US_ASCII);
            if (!tail.startsWith("SHA256|") || !HEX64.matcher(tail.substring(7)).matches()) {
                throw new IllegalArgumentException("malformed checksum line");
            }
            byte[] body = Arrays.copyOf(raw, prevNl + 1);
            String expected = sha256Hex(body);
            if (!expected.equals(tail.substring(7))) {
                throw new IllegalArgumentException("SHA-256 checksum mismatch");
            }
            return new String(body, StandardCharsets.US_ASCII);
        } catch (RuntimeException ex) {
            throw new StoreException(Reason.CORRUPT, "corrupt canonical store: " + ex.getMessage(), ex);
        }
    }

    public static DurableCanonicalStore createNew(Path path, String initialBodyAscii) throws StoreException {
        Path f = normalize(path);
        if (Files.exists(f, LinkOption.NOFOLLOW_LINKS)) {
            throw new StoreException(Reason.ALREADY_EXISTS, "store file already exists");
        }
        LockHeld held = acquireLock(f);
        boolean ok = false;
        try {
            if (Files.exists(f, LinkOption.NOFOLLOW_LINKS)) {
                throw new StoreException(Reason.ALREADY_EXISTS, "store file already exists");
            }
            byte[] framed = frameCanonicalBody(initialBodyAscii);
            DurableCanonicalStore store = new DurableCanonicalStore(f, held.ch, held.lock, null);
            try {
                store.writeAtomic(framed);
                store.lastKnownDiskBytes = framed;
                store.syncDirectory();
            } catch (IOException e) {
                throw new StoreException(Reason.IO, "failed to create store: " + e.getMessage(), e);
            }
            ok = true;
            return store;
        } finally {
            if (!ok) held.release();
        }
    }

    public static DurableCanonicalStore openExisting(Path path) throws StoreException {
        Path f = normalize(path);
        requireExistingRegular(f);
        LockHeld held = acquireLock(f);
        boolean ok = false;
        try {
            requireExistingRegular(f);
            byte[] raw = readBounded(f);
            verifyAndExtractBody(raw);
            DurableCanonicalStore store = new DurableCanonicalStore(f, held.ch, held.lock, raw);
            ok = true;
            return store;
        } finally {
            if (!ok) held.release();
        }
    }

    /** Read-only inspection without taking a writer lock; verifies ASCII + SHA-256. */
    public static String readBodyReadOnly(Path path) throws StoreException {
        Path f = normalize(path);
        requireExistingRegular(f);
        return verifyAndExtractBody(readBounded(f));
    }

    public synchronized String currentBody() throws StoreException {
        ensureOpen();
        return verifyAndExtractBody(lastKnownDiskBytes);
    }

    public synchronized void setFaultHook(FaultHook hook) { this.faultHook = hook == null ? FaultHook.NOOP : hook; }
    public synchronized Optional<String> fault() { return Optional.ofNullable(fault); }
    public synchronized DirectorySync directorySync() { return directorySync; }
    public Path file() { return file; }

    public synchronized void persistBody(String nextBodyAscii) {
        ensureWritable();
        byte[] framed = frameCanonicalBody(nextBodyAscii);
        if (framed.length > MAX_FILE_BYTES) {
            faultNow("store would exceed MAX_FILE_BYTES");
            throw new StoreFaultException(fault);
        }
        try {
            requireExistingRegular(file);
            byte[] onDisk = readBounded(file);
            if (!Arrays.equals(onDisk, lastKnownDiskBytes)) {
                throw new IOException("external modification detected on disk; refusing to overwrite");
            }
            writeAtomic(framed);
        } catch (IOException | RuntimeException e) {
            faultNow("persist failed (disk unchanged or unknown): " + e.getMessage());
            throw new StoreFaultException(fault, e);
        }
        lastKnownDiskBytes = framed;
        try {
            faultHook.onStep(InjectPoint.AFTER_ATOMIC_MOVE_BEFORE_DIR_SYNC, file);
            syncDirectory();
        } catch (IOException | RuntimeException e) {
            faultNow("directory sync failed after rename, durability unconfirmed: " + e.getMessage());
            throw new StoreFaultException(fault, e);
        }
    }

    private void writeAtomic(byte[] data) throws IOException {
        if (Files.exists(temp, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(temp, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("temp path occupied by non-regular file");
            }
            Files.delete(temp);
        }
        boolean moved = false;
        try {
            faultHook.onStep(InjectPoint.BEFORE_TMP_WRITE, file);
            try (FileChannel ch = FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer bb = ByteBuffer.wrap(data);
                while (bb.hasRemaining()) ch.write(bb);
                ch.force(true);
            }
            faultHook.onStep(InjectPoint.BEFORE_ATOMIC_MOVE, file);
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                throw new IOException("atomic move not supported; refusing non-atomic fallback", e);
            }
            moved = true;
        } finally {
            if (!moved) {
                try { Files.deleteIfExists(temp); } catch (IOException | RuntimeException ignored) {}
            }
        }
    }

    private void syncDirectory() throws IOException {
        try (FileChannel d = FileChannel.open(directory, StandardOpenOption.READ)) {
            d.force(true);
            directorySync = DirectorySync.SYNCED;
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            if (WINDOWS) {
                directorySync = DirectorySync.UNSUPPORTED;
                return;
            }
            throw new IOException("directory fsync failed: " + e.getMessage(), e);
        }
    }

    private void ensureOpen() { if (closed) throw new IllegalStateException("store is closed"); }
    private void ensureWritable() {
        ensureOpen();
        if (fault != null) throw new StoreFaultException("store is in sticky fault state: " + fault);
    }
    private void faultNow(String msg) { if (fault == null) fault = msg; }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try { fileLock.release(); } catch (IOException | RuntimeException ignored) {}
        try { lockChannel.close(); } catch (IOException | RuntimeException ignored) {}
    }

    private record LockHeld(FileChannel ch, FileLock lock) {
        void release() {
            try { lock.release(); } catch (IOException | RuntimeException ignored) {}
            try { ch.close(); } catch (IOException | RuntimeException ignored) {}
        }
    }

    private static LockHeld acquireLock(Path f) throws StoreException {
        Path lockPath = f.resolveSibling(f.getFileName().toString() + LOCK_SUFFIX);
        FileChannel ch = null;
        try {
            ch = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            FileLock lock;
            try { lock = ch.tryLock(); } catch (OverlappingFileLockException e) { lock = null; }
            if (lock == null) {
                ch.close();
                throw new StoreException(Reason.LOCKED, "store locked by another instance");
            }
            return new LockHeld(ch, lock);
        } catch (StoreException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            if (ch != null) try { ch.close(); } catch (IOException ignored) {}
            throw new StoreException(Reason.IO, "cannot lock store: " + e.getMessage(), e);
        }
    }

    private static void requireExistingRegular(Path f) throws StoreException {
        if (!Files.exists(f, LinkOption.NOFOLLOW_LINKS)) throw new StoreException(Reason.MISSING, "store file is missing");
        if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) throw new StoreException(Reason.CORRUPT, "store path is not a regular file");
    }

    private static byte[] readBounded(Path f) throws StoreException {
        try {
            long sz = Files.size(f);
            if (sz > MAX_FILE_BYTES) throw new StoreException(Reason.TOO_LARGE, "store exceeds max bytes");
            try (var in = Files.newInputStream(f, LinkOption.NOFOLLOW_LINKS)) {
                byte[] data = in.readNBytes(MAX_FILE_BYTES + 1);
                if (data.length > MAX_FILE_BYTES) throw new StoreException(Reason.TOO_LARGE, "store exceeds max bytes");
                return data;
            }
        } catch (StoreException e) {
            throw e;
        } catch (IOException e) {
            throw new StoreException(Reason.IO, "cannot read store: " + e.getMessage(), e);
        }
    }

    private static Path normalize(Path file) throws StoreException {
        if (file == null || file.getFileName() == null) throw new StoreException(Reason.INVALID_PATH, "null path");
        String name = file.getFileName().toString();
        if (name.endsWith(LOCK_SUFFIX) || name.endsWith(TEMP_SUFFIX)) throw new StoreException(Reason.INVALID_PATH, "reserved suffix");
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent == null) throw new StoreException(Reason.INVALID_PATH, "no parent");
            Files.createDirectories(parent);
            Path real = parent.toRealPath();
            return real.resolve(name);
        } catch (IOException e) {
            throw new StoreException(Reason.INVALID_PATH, "inaccessible parent: " + e.getMessage(), e);
        }
    }
}
