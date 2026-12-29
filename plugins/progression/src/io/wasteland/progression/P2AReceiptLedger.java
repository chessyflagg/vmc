package io.wasteland.progression;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Independent, durable per-chapter reward-receipt ledger of the P2-A "append-only feedback" rewards.
 * Pure Java standard library. Not Bukkit aware, never touches the old CampaignLedger, never hands out items.
 *
 * <p>Each settled chapter is stored once as a complete, immutable {@link P2AAllocation.Settlement}
 * snapshot (rules hash, input hash, pool totals, every player's exact score, tier, base materials and the
 * concrete choice options). A chapter can never be re-priced: committing the identical snapshot again is a
 * no-op ({@code false}); a different snapshot for a settled chapter is rejected.
 *
 * <p>Per (chapter, UUID) there is exactly one receipt: EMPTY (nothing to claim), AVAILABLE, IN_FLIGHT, DONE.
 * {@link #beginClaim} atomically persists IN_FLIGHT together with the locked choice and the concrete delivery
 * quantities BEFORE the caller touches any inventory. This class never moves IN_FLIGHT by itself; the caller
 * reports the outcome with {@link #resolveClaim}. IN_FLIGHT after a crash is "uncertain" and must be
 * reconciled by a human (see {@link #inFlight()}). Exactly-once across the Bukkit player data is NOT claimed.
 *
 * <p>Persistence: one canonical ASCII file (see DELIVERY.md) with a trailing SHA-256 line, replaced through a
 * same-directory temp file + fsync + ATOMIC_MOVE. Any failure puts the ledger in a sticky fault state:
 * no further writes are accepted, nothing is retried or rolled back automatically.
 * A sibling {@code <file>.lock} file is held (OS file lock) while the instance is open: single writer.
 *
 * <p>Thread-safe (all public instance methods are synchronized). UUIDs are never logged or put into
 * exception messages; they are only returned to the caller.
 */
public final class P2AReceiptLedger implements AutoCloseable {

    public static final String FORMAT_HEADER = "P2A-RECEIPT-LEDGER|1";
    /** Hard bound for the ledger file (read and write). */
    public static final int MAX_FILE_BYTES = 64 << 20;
    /** A new chapter commit is refused if the resulting file would exceed this (leaves room for state growth). */
    public static final int COMMIT_SOFT_LIMIT_BYTES = 32 << 20;
    public static final int MAX_PLAYERS_PER_CHAPTER = 1000;
    public static final String LOCK_SUFFIX = ".lock";
    public static final String TEMP_SUFFIX = ".tmp";

    private static final Pattern MATERIAL = Pattern.compile("[A-Z0-9_]{1,64}");
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final int MAX_FRACTION_BITS = 512;
    private static final int MAX_SUM_BITS = 2048;
    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows");
    private static final UUID NIL_UUID = new UUID(0L, 0L);

    // ------------------------------------------------------------------ public data

    public enum Status { AVAILABLE, IN_FLIGHT, DONE, EMPTY }

    public enum Reason { ALREADY_EXISTS, MISSING, CORRUPT, LOCKED, TOO_LARGE, IO, INVALID_PATH }

    public enum DirectorySync { UNKNOWN, SYNCED, UNSUPPORTED }

    /** Checked failure of {@link #createNew} / {@link #openExisting}. */
    public static final class LedgerException extends IOException {
        private static final long serialVersionUID = 1L;
        private final Reason reason;

        public LedgerException(Reason reason, String message) {
            super(message);
            this.reason = reason;
        }

        public LedgerException(Reason reason, String message, Throwable cause) {
            super(message, cause);
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }
    }

    /** Thrown by every write (and the one that failed) once a persist failure has occurred. */
    public static final class LedgerFaultException extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        public LedgerFaultException(String message) {
            super(message);
        }

        public LedgerFaultException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Immutable view of one receipt.
     *
     * @param baseMaterials  materials granted regardless of choice (pool share + fallback bread); may be empty
     * @param choiceTier     NONE / STANDARD / MAJOR from the saved snapshot
     * @param choiceOptions  the saved concrete options (empty for NONE, else 3: engineering, equipment, memorial)
     * @param choiceId       locked choice (null until a claim was started; stays locked afterwards)
     * @param delivery       concrete quantities fixed at beginClaim (empty until then); base + chosen option
     */
    public record Receipt(int chapter, UUID player, Status status, Map<String, Integer> baseMaterials,
                          ChoiceTier choiceTier, List<P2APlan.ChoiceOption> choiceOptions, String choiceId,
                          Map<String, Integer> delivery, String rulesHash, String inputHash,
                          String snapshotSha256) {
        public Receipt {
            baseMaterials = immutableCopy(baseMaterials);
            choiceOptions = List.copyOf(choiceOptions);
            delivery = immutableCopy(delivery);
        }
    }

    /**
     * The single in-flight claim returned by {@link #beginClaim}. The ledger is already IN_FLIGHT on disk.
     *
     * @param choiceId    null for tier NONE
     * @param choiceItems items of the chosen option (empty for NONE)
     * @param delivery    exactly what the caller may now try to hand out (base + choiceItems, merged)
     */
    public record Claim(int chapter, UUID player, ChoiceTier tier, String choiceId,
                        Map<String, Integer> baseMaterials, List<P2APlan.ItemAmount> choiceItems,
                        Map<String, Integer> delivery, String snapshotSha256) {
        public Claim {
            baseMaterials = immutableCopy(baseMaterials);
            choiceItems = List.copyOf(choiceItems);
            delivery = immutableCopy(delivery);
        }
    }

    // ------------------------------------------------------------------ internal state

    private record RState(Status status, String choice, Map<String, Integer> delivery) {
    }

    private record ChapterData(P2AAllocation.Settlement settlement, String sha,
                               Map<UUID, P2AAllocation.PlayerResult> results, Map<UUID, RState> states) {
    }

    private record Held(FileChannel channel, FileLock lock) {
        void release() {
            try {
                lock.release();
            } catch (IOException | RuntimeException ignored) {
                // closing the channel below releases the lock anyway
            }
            try {
                channel.close();
            } catch (IOException | RuntimeException ignored) {
                // nothing more can be done
            }
        }
    }

    private final Path file;
    private final Path directory;
    private final Path temp;
    private final Held held;
    private SortedMap<Integer, ChapterData> chapters;
    private String fault;
    private boolean closed;
    private DirectorySync directorySync = DirectorySync.UNKNOWN;

    private P2AReceiptLedger(Path file, Path directory, Held held, SortedMap<Integer, ChapterData> chapters) {
        this.file = file;
        this.directory = directory;
        this.temp = directory.resolve(file.getFileName().toString() + TEMP_SUFFIX);
        this.held = held;
        this.chapters = chapters;
    }

    // ------------------------------------------------------------------ open / create

    /**
     * First-time creation. Rejects if the file (or a dangling link of that name) already exists. The parent
     * directory must already exist. Writes an empty, valid ledger atomically.
     */
    public static P2AReceiptLedger createNew(Path file) throws LedgerException {
        Path f = normalize(file);
        if (Files.exists(f, LinkOption.NOFOLLOW_LINKS)) {
            throw new LedgerException(Reason.ALREADY_EXISTS, "ledger file already exists; refusing to create");
        }
        Held h = acquire(f);
        boolean ok = false;
        try {
            if (Files.exists(f, LinkOption.NOFOLLOW_LINKS)) {
                throw new LedgerException(Reason.ALREADY_EXISTS, "ledger file already exists; refusing to create");
            }
            P2AReceiptLedger ledger = new P2AReceiptLedger(f, f.getParent(), h, new TreeMap<>());
            try {
                ledger.writeAtomic(serialize(ledger.chapters));
                ledger.syncDirectory();
            } catch (IOException e) {
                throw new LedgerException(Reason.IO, "cannot create ledger file: " + e, e);
            }
            ok = true;
            return ledger;
        } finally {
            if (!ok) {
                h.release();
            }
        }
    }

    /** Opens an existing, valid ledger. Missing or corrupt files are never rebuilt. */
    public static P2AReceiptLedger openExisting(Path file) throws LedgerException {
        Path f = normalize(file);
        requireExistingRegular(f);
        Held h = acquire(f);
        boolean ok = false;
        try {
            requireExistingRegular(f);
            byte[] data = readBounded(f);
            SortedMap<Integer, ChapterData> parsed = decode(data);
            P2AReceiptLedger ledger = new P2AReceiptLedger(f, f.getParent(), h, parsed);
            ok = true;
            return ledger;
        } finally {
            if (!ok) {
                h.release();
            }
        }
    }

    private static void requireExistingRegular(Path f) throws LedgerException {
        if (!Files.exists(f, LinkOption.NOFOLLOW_LINKS)) {
            throw new LedgerException(Reason.MISSING, "ledger file is missing; it is never rebuilt automatically");
        }
        if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) {
            throw new LedgerException(Reason.CORRUPT, "ledger path is not a regular file");
        }
    }

    private static Path normalize(Path file) throws LedgerException {
        if (file == null || file.getFileName() == null) {
            throw new LedgerException(Reason.INVALID_PATH, "ledger path must name a file");
        }
        String name = file.getFileName().toString();
        if (name.endsWith(LOCK_SUFFIX) || name.endsWith(TEMP_SUFFIX)) {
            throw new LedgerException(Reason.INVALID_PATH, "ledger file name must not end with .lock/.tmp");
        }
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent == null) {
                throw new LedgerException(Reason.INVALID_PATH, "ledger path has no parent directory");
            }
            Path real = parent.toRealPath();
            if (!Files.isDirectory(real)) {
                throw new LedgerException(Reason.INVALID_PATH, "ledger parent is not a directory");
            }
            return real.resolve(name);
        } catch (IOException e) {
            throw new LedgerException(Reason.INVALID_PATH, "ledger parent directory is not accessible: " + e, e);
        }
    }

    private static Held acquire(Path f) throws LedgerException {
        Path lockPath = f.resolveSibling(f.getFileName().toString() + LOCK_SUFFIX);
        FileChannel ch = null;
        try {
            ch = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            FileLock lock;
            try {
                lock = ch.tryLock();
            } catch (OverlappingFileLockException e) {
                lock = null;
            }
            if (lock == null) {
                ch.close();
                throw new LedgerException(Reason.LOCKED, "ledger is locked by another instance");
            }
            return new Held(ch, lock);
        } catch (LedgerException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            if (ch != null) {
                try {
                    ch.close();
                } catch (IOException ignored) {
                    // best effort
                }
            }
            throw new LedgerException(Reason.IO, "cannot lock ledger: " + e, e);
        }
    }

    private static byte[] readBounded(Path f) throws LedgerException {
        try {
            long size = Files.size(f);
            if (size > MAX_FILE_BYTES) {
                throw new LedgerException(Reason.TOO_LARGE, "ledger file larger than " + MAX_FILE_BYTES + " bytes");
            }
            try (var in = Files.newInputStream(f, LinkOption.NOFOLLOW_LINKS)) {
                byte[] data = in.readNBytes(MAX_FILE_BYTES + 1);
                if (data.length > MAX_FILE_BYTES) {
                    throw new LedgerException(Reason.TOO_LARGE, "ledger file larger than " + MAX_FILE_BYTES + " bytes");
                }
                return data;
            }
        } catch (IOException e) {
            if (e instanceof LedgerException le) {
                throw le;
            }
            throw new LedgerException(Reason.IO, "cannot read ledger file: " + e, e);
        }
    }

    // ------------------------------------------------------------------ queries

    public synchronized boolean hasChapter(int chapter) {
        ensureOpen();
        return chapters.containsKey(chapter);
    }

    public synchronized int chapterCount() {
        ensureOpen();
        return chapters.size();
    }

    /** Settled chapter numbers, ascending. */
    public synchronized List<Integer> settledChapters() {
        ensureOpen();
        return List.copyOf(chapters.keySet());
    }

    /** The stored immutable snapshot of a settled chapter. */
    public synchronized Optional<P2AAllocation.Settlement> settlement(int chapter) {
        ensureOpen();
        ChapterData cd = chapters.get(chapter);
        return cd == null ? Optional.empty() : Optional.of(cd.settlement());
    }

    public synchronized Optional<Receipt> receipt(int chapter, UUID player) {
        ensureOpen();
        Objects.requireNonNull(player, "player");
        ChapterData cd = chapters.get(chapter);
        if (cd == null) {
            return Optional.empty();
        }
        RState st = cd.states().get(player);
        if (st == null) {
            return Optional.empty();
        }
        return Optional.of(toReceipt(chapter, cd, player, st));
    }

    /** AVAILABLE receipts of the player, ascending chapter. */
    public synchronized List<Receipt> available(UUID player) {
        ensureOpen();
        Objects.requireNonNull(player, "player");
        List<Receipt> out = new ArrayList<>();
        for (Map.Entry<Integer, ChapterData> e : chapters.entrySet()) {
            RState st = e.getValue().states().get(player);
            if (st != null && st.status() == Status.AVAILABLE) {
                out.add(toReceipt(e.getKey(), e.getValue(), player, st));
            }
        }
        return List.copyOf(out);
    }

    /** All IN_FLIGHT receipts (uncertain deliveries awaiting human reconciliation), by chapter then UUID text. */
    public synchronized List<Receipt> inFlight() {
        ensureOpen();
        List<Receipt> out = new ArrayList<>();
        for (Map.Entry<Integer, ChapterData> e : chapters.entrySet()) {
            for (P2AAllocation.PlayerResult p : e.getValue().settlement().players()) {
                RState st = e.getValue().states().get(p.player());
                if (st != null && st.status() == Status.IN_FLIGHT) {
                    out.add(toReceipt(e.getKey(), e.getValue(), p.player(), st));
                }
            }
        }
        return List.copyOf(out);
    }

    /** Sticky fault description, or empty if healthy. */
    public synchronized Optional<String> fault() {
        return Optional.ofNullable(fault);
    }

    public synchronized boolean isClosed() {
        return closed;
    }

    /** Whether the last persist could fsync the directory (Windows normally cannot: UNSUPPORTED). */
    public synchronized DirectorySync directorySync() {
        return directorySync;
    }

    public Path file() {
        return file;
    }

    private Receipt toReceipt(int chapter, ChapterData cd, UUID player, RState st) {
        P2AAllocation.PlayerResult p = cd.results().get(player);
        P2AAllocation.Settlement s = cd.settlement();
        return new Receipt(chapter, player, st.status(), p.materials(), p.tier(), p.choiceOptions(), st.choice(),
                st.delivery(), s.rulesHash(), s.inputHash(), cd.sha());
    }

    // ------------------------------------------------------------------ writes

    /**
     * Stores the settlement as an immutable chapter snapshot together with one receipt per player.
     *
     * @return true if newly stored; false if the identical snapshot is already stored
     * @throws IllegalArgumentException the snapshot is invalid, too large, or differs from the stored one
     *                                  (no re-pricing); the ledger stays healthy
     * @throws LedgerFaultException     persisting failed (ledger is now faulted) or it was already faulted
     */
    public synchronized boolean commitSettlement(P2AAllocation.Settlement settlement) {
        ensureWritable();
        validateSettlementSafe(settlement);
        int chapter = settlement.chapter();
        String sha = settlement.snapshotSha256();
        ChapterData existing = chapters.get(chapter);
        if (existing != null) {
            if (existing.sha().equals(sha) && existing.settlement().equals(settlement)) {
                return false;
            }
            throw new IllegalArgumentException("chapter " + chapter
                    + " is already settled with a different snapshot; re-pricing is refused");
        }
        Map<UUID, RState> states = new HashMap<>();
        for (P2AAllocation.PlayerResult p : settlement.players()) {
            boolean empty = p.materials().isEmpty() && p.tier() == ChoiceTier.NONE;
            states.put(p.player(), new RState(empty ? Status.EMPTY : Status.AVAILABLE, null, Map.of()));
        }
        ChapterData cd = chapterData(settlement, sha, states);
        install(chapter, cd, true);
        return true;
    }

    /**
     * Starts the single claim of an AVAILABLE receipt: persists IN_FLIGHT, the locked choice and the concrete
     * delivery quantities, then returns the claim. Returns empty (nothing written) when the receipt is missing,
     * not AVAILABLE (EMPTY, already IN_FLIGHT or DONE), the choice is not valid for the saved tier (NONE needs
     * null/empty; otherwise one of engineering/equipment/memorial), or differs from an already locked choice.
     * The caller must reserve inventory space, hand out items and then call {@link #resolveClaim}.
     */
    public synchronized Optional<Claim> beginClaim(int chapter, UUID player, String choiceId) {
        ensureWritable();
        checkChapter(chapter);
        Objects.requireNonNull(player, "player");
        ChapterData cd = chapters.get(chapter);
        if (cd == null) {
            return Optional.empty();
        }
        RState st = cd.states().get(player);
        P2AAllocation.PlayerResult p = cd.results().get(player);
        if (st == null || p == null || st.status() != Status.AVAILABLE) {
            return Optional.empty();
        }
        String choice;
        List<P2APlan.ItemAmount> items;
        if (p.tier() == ChoiceTier.NONE) {
            if (choiceId != null && !choiceId.isEmpty()) {
                return Optional.empty();
            }
            choice = null;
            items = List.of();
        } else {
            if (choiceId == null) {
                return Optional.empty();
            }
            P2APlan.ChoiceOption option = findOption(p, choiceId);
            if (option == null) {
                return Optional.empty();
            }
            if (st.choice() != null && !st.choice().equals(choiceId)) {
                return Optional.empty();
            }
            choice = choiceId;
            items = option.items();
        }
        Map<String, Integer> delivery = merge(p.materials(), items);
        if (delivery.isEmpty()) {
            return Optional.empty();
        }
        if (!st.delivery().isEmpty() && !st.delivery().equals(delivery)) {
            faultNow("stored delivery of a locked receipt is inconsistent");
            throw new LedgerFaultException(fault);
        }
        RState next = new RState(Status.IN_FLIGHT, choice, delivery);
        install(chapter, withState(cd, player, next), false);
        return Optional.of(new Claim(chapter, player, p.tier(), choice, p.materials(), items, delivery, cd.sha()));
    }

    /**
     * Records the caller's outcome of an IN_FLIGHT claim: delivered=true -> DONE; false -> AVAILABLE with the
     * choice and delivery quantities kept locked. Returns false (nothing written) if the receipt is not IN_FLIGHT.
     * Authorization of the (console) operator is the caller's job.
     */
    public synchronized boolean resolveClaim(int chapter, UUID player, boolean delivered) {
        ensureWritable();
        checkChapter(chapter);
        Objects.requireNonNull(player, "player");
        ChapterData cd = chapters.get(chapter);
        if (cd == null) {
            return false;
        }
        RState st = cd.states().get(player);
        if (st == null || st.status() != Status.IN_FLIGHT) {
            return false;
        }
        RState next = new RState(delivered ? Status.DONE : Status.AVAILABLE, st.choice(), st.delivery());
        install(chapter, withState(cd, player, next), false);
        return true;
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        held.release();
    }

    // ------------------------------------------------------------------ write plumbing

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("ledger is closed");
        }
    }

    private void ensureWritable() {
        ensureOpen();
        if (fault != null) {
            throw new LedgerFaultException("ledger is in fault state, writes are refused: " + fault);
        }
    }

    private static void checkChapter(int chapter) {
        if (chapter < 1 || chapter > P2APlan.CHAPTER_COUNT) {
            throw new IllegalArgumentException("chapter out of range 1.." + P2APlan.CHAPTER_COUNT);
        }
    }

    private static ChapterData withState(ChapterData cd, UUID player, RState next) {
        Map<UUID, RState> states = new HashMap<>(cd.states());
        states.put(player, next);
        return new ChapterData(cd.settlement(), cd.sha(), cd.results(), states);
    }

    private static ChapterData chapterData(P2AAllocation.Settlement s, String sha, Map<UUID, RState> states) {
        Map<UUID, P2AAllocation.PlayerResult> results = new HashMap<>();
        for (P2AAllocation.PlayerResult p : s.players()) {
            results.put(p.player(), p);
        }
        return new ChapterData(s, sha, results, states);
    }

    private void faultNow(String message) {
        if (fault == null) {
            fault = message;
        }
    }

    /** Persist the new chapter map; memory is replaced only after the atomic rename succeeded. */
    private void install(int chapter, ChapterData cd, boolean softLimit) {
        SortedMap<Integer, ChapterData> next = new TreeMap<>(chapters);
        next.put(chapter, cd);
        byte[] data = serialize(next);
        if (softLimit && data.length > COMMIT_SOFT_LIMIT_BYTES) {
            throw new IllegalArgumentException("ledger would exceed " + COMMIT_SOFT_LIMIT_BYTES + " bytes");
        }
        if (data.length > MAX_FILE_BYTES) {
            faultNow("ledger would exceed " + MAX_FILE_BYTES + " bytes");
            throw new LedgerFaultException(fault);
        }
        try {
            requireExistingRegular(file); if (!Arrays.equals(readBounded(file), serialize(chapters))) throw new IOException("ledger changed while open; refuse to overwrite");
            writeAtomic(data);
        } catch (IOException | RuntimeException e) {
            faultNow("persist failed (state on disk unchanged or unknown): " + e);
            throw new LedgerFaultException(fault, e);
        }
        chapters = next;
        try {
            syncDirectory();
        } catch (IOException | RuntimeException e) {
            faultNow("directory fsync failed after rename, durability unconfirmed: " + e);
            throw new LedgerFaultException(fault, e);
        }
    }

    private void writeAtomic(byte[] data) throws IOException {
        if (Files.exists(temp, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(temp, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("temp path is occupied by a non-regular file");
            }
            Files.delete(temp); // only our own stale temp name; we hold the single-writer lock
        }
        boolean moved = false;
        try {
            try (FileChannel ch = FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer bb = ByteBuffer.wrap(data);
                while (bb.hasRemaining()) {
                    ch.write(bb);
                }
                ch.force(true);
            }
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                throw new IOException("atomic move not supported here; refusing non-atomic fallback", e);
            }
            moved = true;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException | RuntimeException ignored) {
                    // our own temp file only; a stale one is replaced on the next write
                }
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
            throw new IOException("directory fsync failed: " + e, e);
        }
    }

    // ------------------------------------------------------------------ serialization

    private static byte[] serialize(SortedMap<Integer, ChapterData> chapters) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append(FORMAT_HEADER).append('\n');
        sb.append("chapters|").append(chapters.size()).append('\n');
        for (ChapterData cd : chapters.values()) {
            P2AAllocation.Settlement s = cd.settlement();
            sb.append("C|").append(s.chapter()).append('|').append(s.rulesHash()).append('|')
                    .append(s.inputHash()).append('|').append(cd.sha()).append('|').append(s.fallbackCount())
                    .append('|').append(s.poolTotals().size()).append('|').append(s.players().size()).append('\n');
            for (Map.Entry<String, Integer> e : s.poolTotals().entrySet()) {
                sb.append("T|").append(e.getKey()).append('|').append(e.getValue()).append('\n');
            }
            for (P2AAllocation.PlayerResult p : s.players()) {
                RState st = cd.states().get(p.player());
                sb.append("P|").append(p.player()).append('|').append(p.scoreNumerator()).append('|')
                        .append(p.scoreDenominator()).append('|').append(p.score().toPlainString()).append('|')
                        .append(p.tier().name()).append('|').append(p.fallbackBread()).append('|')
                        .append(mapText(p.poolMaterials())).append('|').append(mapText(p.materials())).append('|')
                        .append(st.status().name()).append('|').append(st.choice() == null ? "-" : st.choice())
                        .append('|').append(mapText(st.delivery())).append('\n');
                for (P2APlan.ChoiceOption o : p.choiceOptions()) {
                    sb.append("O|").append(o.tier().name()).append('|').append(o.choice()).append('|')
                            .append(Base64.getEncoder().encodeToString(o.name().getBytes(StandardCharsets.UTF_8)))
                            .append('|').append(itemsText(o.items())).append('\n');
                }
            }
        }
        byte[] body = sb.toString().getBytes(StandardCharsets.US_ASCII);
        byte[] tail = ("SHA256|" + sha256Hex(body) + "\n").getBytes(StandardCharsets.US_ASCII);
        byte[] out = Arrays.copyOf(body, body.length + tail.length);
        System.arraycopy(tail, 0, out, body.length, tail.length);
        return out;
    }

    private static String mapText(Map<String, Integer> m) {
        if (m.isEmpty()) {
            return "-";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Integer> e : m.entrySet()) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(e.getKey()).append(':').append(e.getValue());
        }
        return sb.toString();
    }

    private static String itemsText(List<P2APlan.ItemAmount> items) {
        StringBuilder sb = new StringBuilder();
        for (P2APlan.ItemAmount a : items) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(a.material()).append(':').append(a.quantity());
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ decoding (strict)

    private static SortedMap<Integer, ChapterData> decode(byte[] data) throws LedgerException {
        try {
            if (data.length < 8 || data[data.length - 1] != '\n') {
                throw new IllegalArgumentException("file is truncated or not newline terminated");
            }
            for (byte b : data) {
                if (b != '\n' && (b < 0x20 || b > 0x7E)) {
                    throw new IllegalArgumentException("file contains a non-printable or non-ASCII byte");
                }
            }
            int prevNl = -1;
            for (int i = data.length - 2; i >= 0; i--) {
                if (data[i] == '\n') {
                    prevNl = i;
                    break;
                }
            }
            if (prevNl < 0) {
                throw new IllegalArgumentException("checksum line missing");
            }
            String last = new String(data, prevNl + 1, data.length - prevNl - 2, StandardCharsets.US_ASCII);
            if (!last.startsWith("SHA256|") || !HASH.matcher(last.substring(7)).matches()) {
                throw new IllegalArgumentException("checksum line malformed");
            }
            byte[] body = Arrays.copyOf(data, prevNl + 1);
            if (!sha256Hex(body).equals(last.substring(7))) {
                throw new IllegalArgumentException("checksum mismatch");
            }
            SortedMap<Integer, ChapterData> parsed = parseBody(new String(body, StandardCharsets.US_ASCII));
            byte[] again = serialize(parsed);
            if (!Arrays.equals(again, data)) {
                throw new IllegalArgumentException("file is not in canonical form");
            }
            return parsed;
        } catch (RuntimeException e) {
            throw new LedgerException(Reason.CORRUPT, "ledger file is corrupt: " + e.getMessage(), e);
        }
    }

    private static final class Lines {
        private final String[] lines;
        private int index;

        Lines(String[] lines) {
            this.lines = lines;
        }

        String line() {
            if (index >= lines.length) {
                throw new IllegalArgumentException("unexpected end of file");
            }
            return lines[index++];
        }

        String[] take(String tag, int fields) {
            String[] f = line().split("\\|", -1);
            if (f.length != fields || !f[0].equals(tag)) {
                throw new IllegalArgumentException("line " + index + ": expected " + tag + " record with "
                        + fields + " fields");
            }
            return f;
        }

        boolean done() {
            return index == lines.length;
        }
    }

    private static SortedMap<Integer, ChapterData> parseBody(String text) {
        String[] arr = text.split("\n", -1);
        if (arr.length < 3 || !arr[arr.length - 1].isEmpty()) {
            throw new IllegalArgumentException("body is not newline terminated");
        }
        Lines ls = new Lines(Arrays.copyOf(arr, arr.length - 1));
        if (!ls.line().equals(FORMAT_HEADER)) {
            throw new IllegalArgumentException("unknown format header");
        }
        int count = Integer.parseInt(ls.take("chapters", 2)[1]);
        if (count < 0 || count > P2APlan.CHAPTER_COUNT) {
            throw new IllegalArgumentException("chapter count out of range");
        }
        SortedMap<Integer, ChapterData> out = new TreeMap<>();
        int lastChapter = 0;
        for (int k = 0; k < count; k++) {
            String[] c = ls.take("C", 8);
            int chapter = Integer.parseInt(c[1]);
            if (chapter <= lastChapter) {
                throw new IllegalArgumentException("chapters not strictly ascending");
            }
            lastChapter = chapter;
            int fallbackCount = Integer.parseInt(c[5]);
            int poolCount = Integer.parseInt(c[6]);
            int playerCount = Integer.parseInt(c[7]);
            if (poolCount < 1 || poolCount > P2APlan.MAX_POOL_MATERIALS
                    || playerCount < 1 || playerCount > MAX_PLAYERS_PER_CHAPTER) {
                throw new IllegalArgumentException("chapter " + chapter + ": pool/player count out of range");
            }
            Map<String, Integer> pool = new LinkedHashMap<>();
            for (int i = 0; i < poolCount; i++) {
                String[] t = ls.take("T", 3);
                if (pool.put(t[1], Integer.parseInt(t[2])) != null) {
                    throw new IllegalArgumentException("chapter " + chapter + ": duplicate pool material");
                }
            }
            List<P2AAllocation.PlayerResult> players = new ArrayList<>();
            Map<UUID, RState> states = new HashMap<>();
            for (int i = 0; i < playerCount; i++) {
                String[] f = ls.take("P", 12);
                UUID id = UUID.fromString(f[1]);
                ChoiceTier tier = ChoiceTier.valueOf(f[5]);
                List<P2APlan.ChoiceOption> options = new ArrayList<>();
                if (tier != ChoiceTier.NONE) {
                    for (int o = 0; o < P2APlan.CHOICE_IDS.size(); o++) {
                        String[] of = ls.take("O", 5);
                        options.add(new P2APlan.ChoiceOption(ChoiceTier.valueOf(of[1]), of[2],
                                decodeName(of[3]), parseItems(of[4])));
                    }
                }
                players.add(new P2AAllocation.PlayerResult(id, new BigInteger(f[2]), new BigInteger(f[3]),
                        new BigDecimal(f[4]), tier, parseMap(f[7]), Integer.parseInt(f[6]), parseMap(f[8]),
                        options));
                String choice = f[10].equals("-") ? null : f[10];
                if (states.put(id, new RState(Status.valueOf(f[9]), choice, immutableCopy(parseMap(f[11])))) != null) {
                    throw new IllegalArgumentException("chapter " + chapter + ": duplicate player");
                }
            }
            P2AAllocation.Settlement s = new P2AAllocation.Settlement(chapter, c[2], c[3], pool, players,
                    fallbackCount);
            validateSettlement(s);
            if (!HASH.matcher(c[4]).matches() || !s.snapshotSha256().equals(c[4])) {
                throw new IllegalArgumentException("chapter " + chapter + ": snapshot sha mismatch");
            }
            for (P2AAllocation.PlayerResult p : s.players()) {
                validateState(p, states.get(p.player()));
            }
            out.put(chapter, chapterData(s, c[4], states));
        }
        if (!ls.done()) {
            throw new IllegalArgumentException("trailing records after the last chapter");
        }
        return out;
    }

    private static Map<String, Integer> parseMap(String s) {
        Map<String, Integer> m = new LinkedHashMap<>();
        if (s.equals("-")) {
            return m;
        }
        for (String part : s.split(",", -1)) {
            int colon = part.indexOf(':');
            if (colon <= 0 || colon != part.lastIndexOf(':')) {
                throw new IllegalArgumentException("malformed material entry");
            }
            if (m.put(part.substring(0, colon), Integer.parseInt(part.substring(colon + 1))) != null) {
                throw new IllegalArgumentException("duplicate material entry");
            }
        }
        return m;
    }

    private static List<P2APlan.ItemAmount> parseItems(String s) {
        List<P2APlan.ItemAmount> out = new ArrayList<>();
        for (String part : s.split(",", -1)) {
            int colon = part.indexOf(':');
            if (colon <= 0 || colon != part.lastIndexOf(':')) {
                throw new IllegalArgumentException("malformed item entry");
            }
            out.add(new P2APlan.ItemAmount(part.substring(0, colon), Integer.parseInt(part.substring(colon + 1))));
        }
        return out;
    }

    private static String decodeName(String b64) {
        byte[] raw = Base64.getDecoder().decode(b64);
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(raw)).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("option name is not valid UTF-8");
        }
    }

    // ------------------------------------------------------------------ validation

    private static IllegalArgumentException bad(String message) {
        return new IllegalArgumentException(message);
    }

    private static void validateSettlementSafe(P2AAllocation.Settlement s) {
        try {
            validateSettlement(s);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("invalid settlement: " + e, e);
        }
    }

    private static void validateSettlement(P2AAllocation.Settlement s) {
        if (s == null) {
            throw bad("settlement is null");
        }
        if (s.chapter() < 1 || s.chapter() > P2APlan.CHAPTER_COUNT) {
            throw bad("chapter out of range");
        }
        checkHash("rulesHash", s.rulesHash());
        checkHash("inputHash", s.inputHash());
        Map<String, Integer> totals = s.poolTotals();
        checkMap("poolTotals", totals, 1, P2APlan.MAX_POOL_MATERIALS, P2APlan.MAX_POOL_QUANTITY);
        List<P2AAllocation.PlayerResult> players = s.players();
        if (players.isEmpty() || players.size() > MAX_PLAYERS_PER_CHAPTER) {
            throw bad("player count must be 1.." + MAX_PLAYERS_PER_CHAPTER);
        }
        Map<String, Long> sums = new HashMap<>();
        BigInteger sumN = BigInteger.ZERO;
        BigInteger sumD = BigInteger.ONE;
        String prev = null;
        int fallback = 0;
        for (P2AAllocation.PlayerResult p : players) {
            if (p == null || p.player() == null || NIL_UUID.equals(p.player())) {
                throw bad("player missing or nil UUID");
            }
            String key = p.player().toString();
            if (prev != null && key.compareTo(prev) <= 0) {
                throw bad("players must be unique and sorted by UUID text ascending");
            }
            prev = key;
            BigInteger num = p.scoreNumerator();
            BigInteger den = p.scoreDenominator();
            if (num == null || den == null || den.signum() <= 0 || num.signum() < 0
                    || num.bitLength() > MAX_FRACTION_BITS || den.bitLength() > MAX_FRACTION_BITS
                    || !num.gcd(den).equals(BigInteger.ONE)
                    || num.compareTo(den.multiply(BigInteger.valueOf(P2APlan.WEIGHT_TOTAL))) > 0) {
                throw bad("score fraction invalid");
            }
            BigDecimal expectedScore = new BigDecimal(num).divide(new BigDecimal(den), P2AAllocation.SCORE_SCALE,
                    RoundingMode.HALF_EVEN);
            if (p.score() == null || !expectedScore.equals(p.score())) {
                throw bad("score does not match its exact fraction");
            }
            if (p.tier() == null || p.tier() != ChoiceTier.classify(num, den)) {
                throw bad("tier does not match score");
            }
            int bread = p.fallbackBread();
            if (bread != 0 && bread != P2APlan.FALLBACK_QUANTITY) {
                throw bad("fallbackBread must be 0 or " + P2APlan.FALLBACK_QUANTITY);
            }
            checkMap("poolMaterials", p.poolMaterials(), 0, P2APlan.MAX_POOL_MATERIALS, P2APlan.MAX_POOL_QUANTITY);
            for (Map.Entry<String, Integer> e : p.poolMaterials().entrySet()) {
                Integer total = totals.get(e.getKey());
                if (total == null || e.getValue() > total) {
                    throw bad("player pool share exceeds the pool");
                }
                sums.merge(e.getKey(), e.getValue().longValue(), Long::sum);
            }
            Map<String, Integer> expectedMaterials = new LinkedHashMap<>(p.poolMaterials());
            if (bread > 0) {
                if (!p.poolMaterials().isEmpty() || num.compareTo(den) < 0) {
                    throw bad("fallback bread requires score >= 1 and no pool share");
                }
                expectedMaterials.merge(P2APlan.FALLBACK_MATERIAL, bread, Integer::sum);
                fallback++;
            }
            checkMap("materials", p.materials(), 0, P2APlan.MAX_POOL_MATERIALS + 1, P2APlan.MAX_POOL_QUANTITY + 1);
            if (!expectedMaterials.equals(p.materials())) {
                throw bad("materials differ from pool share plus fallback bread");
            }
            checkOptions(p.tier(), p.choiceOptions());
            sumN = sumN.multiply(den).add(num.multiply(sumD));
            sumD = sumD.multiply(den);
            BigInteger g = sumN.gcd(sumD);
            if (g.signum() > 0) {
                sumN = sumN.divide(g);
                sumD = sumD.divide(g);
            }
            if (sumD.bitLength() > MAX_SUM_BITS) {
                throw bad("score denominators too large");
            }
        }
        for (Map.Entry<String, Integer> e : totals.entrySet()) {
            Long distributed = sums.get(e.getKey());
            if (distributed == null || distributed.longValue() != e.getValue().longValue()) {
                throw bad("pool is not fully and exactly distributed");
            }
        }
        if (!sumD.equals(BigInteger.ONE) || !sumN.equals(BigInteger.valueOf(P2APlan.WEIGHT_TOTAL))) {
            throw bad("scores do not add up to " + P2APlan.WEIGHT_TOTAL);
        }
        if (fallback != s.fallbackCount() || fallback > P2APlan.FALLBACK_MAX_PLAYERS) {
            throw bad("fallbackCount mismatch or above " + P2APlan.FALLBACK_MAX_PLAYERS);
        }
    }

    private static void checkHash(String what, String v) {
        if (v == null || !HASH.matcher(v).matches()) {
            throw bad(what + " must be 64 lower-case hex characters");
        }
    }

    private static void checkMap(String what, Map<String, Integer> m, int minSize, int maxSize, int maxQty) {
        if (m == null || m.size() < minSize || m.size() > maxSize) {
            throw bad(what + " size out of range");
        }
        for (Map.Entry<String, Integer> e : m.entrySet()) {
            if (e.getKey() == null || !MATERIAL.matcher(e.getKey()).matches()) {
                throw bad(what + " has an invalid material name");
            }
            Integer v = e.getValue();
            if (v == null || v < 1 || v > maxQty) {
                throw bad(what + " has a quantity out of range");
            }
        }
    }

    private static void checkOptions(ChoiceTier tier, List<P2APlan.ChoiceOption> options) {
        if (tier == ChoiceTier.NONE) {
            if (!options.isEmpty()) {
                throw bad("tier NONE must have no choice options");
            }
            return;
        }
        if (options.size() != P2APlan.CHOICE_IDS.size()) {
            throw bad("a choice tier needs exactly " + P2APlan.CHOICE_IDS.size() + " options");
        }
        for (int i = 0; i < options.size(); i++) {
            P2APlan.ChoiceOption o = options.get(i);
            if (o == null || o.tier() != tier || o.choice() == null || !o.choice().equals(P2APlan.CHOICE_IDS.get(i))) {
                throw bad("choice option tier/id mismatch");
            }
            checkText(o.name());
            List<P2APlan.ItemAmount> items = o.items();
            if (items.isEmpty() || items.size() > P2APlan.MAX_OPTION_ITEMS) {
                throw bad("option item count out of range");
            }
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (P2APlan.ItemAmount a : items) {
                if (a == null || a.material() == null || !MATERIAL.matcher(a.material()).matches()
                        || a.quantity() < 1 || a.quantity() > P2APlan.MAX_ITEM_QUANTITY
                        || !seen.add(a.material())) {
                    throw bad("option item invalid or duplicated");
                }
            }
        }
    }

    private static void checkText(String name) {
        if (name == null || name.isEmpty() || name.length() > P2APlan.MAX_NAME_LENGTH
                || name.indexOf('|') >= 0 || !name.equals(name.strip())) {
            throw bad("option name must be 1.." + P2APlan.MAX_NAME_LENGTH
                    + " characters, no '|' and no surrounding whitespace");
        }
        for (int i = 0; i < name.length(); ) {
            int cp = name.codePointAt(i);
            i += Character.charCount(cp);
            int type = Character.getType(cp);
            if (Character.isISOControl(cp) || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR || type == Character.FORMAT
                    || type == Character.PRIVATE_USE || type == Character.UNASSIGNED
                    || type == Character.SURROGATE) {
                throw bad("option name contains a control/format/unassigned character");
            }
        }
    }

    private static void validateState(P2AAllocation.PlayerResult p, RState st) {
        if (st == null || st.status() == null || st.delivery() == null) {
            throw bad("receipt state missing");
        }
        boolean empty = p.materials().isEmpty() && p.tier() == ChoiceTier.NONE;
        if (empty) {
            if (st.status() != Status.EMPTY || st.choice() != null || !st.delivery().isEmpty()) {
                throw bad("EMPTY receipt carries claim data");
            }
            return;
        }
        if (st.status() == Status.EMPTY) {
            throw bad("claimable receipt marked EMPTY");
        }
        boolean locked;
        Map<String, Integer> expected = null;
        if (p.tier() == ChoiceTier.NONE) {
            if (st.choice() != null) {
                throw bad("tier NONE cannot have a choice");
            }
            locked = !st.delivery().isEmpty();
            if (locked) {
                expected = p.materials();
            }
        } else if (st.choice() == null) {
            locked = false;
        } else {
            P2APlan.ChoiceOption o = findOption(p, st.choice());
            if (o == null) {
                throw bad("locked choice is not an option of the saved snapshot");
            }
            locked = true;
            expected = merge(p.materials(), o.items());
        }
        if (locked) {
            if (!st.delivery().equals(expected)) {
                throw bad("locked delivery differs from the saved snapshot");
            }
        } else if (!st.delivery().isEmpty() || st.status() != Status.AVAILABLE) {
            throw bad("unlocked receipt must be AVAILABLE without delivery");
        }
    }

    private static P2APlan.ChoiceOption findOption(P2AAllocation.PlayerResult p, String choiceId) {
        for (P2APlan.ChoiceOption o : p.choiceOptions()) {
            if (o.choice().equals(choiceId)) {
                return o;
            }
        }
        return null;
    }

    private static Map<String, Integer> merge(Map<String, Integer> base, List<P2APlan.ItemAmount> items) {
        Map<String, Integer> r = new LinkedHashMap<>(base);
        for (P2APlan.ItemAmount a : items) {
            r.merge(a.material(), a.quantity(), Math::addExact);
        }
        return immutableCopy(r);
    }

    private static <K, V> Map<K, V> immutableCopy(Map<K, V> m) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(m));
    }

    private static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
