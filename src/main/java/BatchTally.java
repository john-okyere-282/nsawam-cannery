import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

// Nsawam Cannery: nightly production tally.
// Reads the day's shift logs, one file per production line per shift, and totals
// how many cases each line produced. Quality-hold cases are counted apart, because
// held stock cannot be shipped yet.
//
// Commands:  run (print the totals once)  |  stress [runs] [threads] (repeat and compare
// with data/EXPECTED.txt). Sample data is created by DataGenerator, not by this class.
public class BatchTally {

    static final Path DATA = Paths.get("data");
    static final Duration JOB_TIMEOUT = Duration.ofMinutes(1);

    // Shared by every worker thread. Each type is itself safe for concurrent use, which is
    // what matters ("final" only stops the reference changing): ConcurrentHashMap.merge,
    // LongAdder.add and Set.add each complete as one atomic step.
    final Map<String, Long> totals = new ConcurrentHashMap<>();   // shippable cases per production line
    final LongAdder heldCases = new LongAdder();                  // quality-hold cases, counted apart
    final Set<String> warnings = ConcurrentHashMap.newKeySet();   // one note per held run, for the morning shift

    // Counts every log reader opened and closed. The stress mode reports them.
    static final AtomicInteger READERS_OPENED = new AtomicInteger();
    static final AtomicInteger READERS_CLOSED = new AtomicInteger();

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "run";
        switch (cmd) {
            case "stress" -> stress(args.length > 1 ? Integer.parseInt(args[1]) : 200,
                                    args.length > 2 ? Integer.parseInt(args[2]) : 16);
            default -> new BatchTally().runOnce();
        }
    }

    // ---------------------------------------------------------------- the job

    // Runs the whole job and returns the grand total of shippable cases.
    long tally(int threads) throws Exception {
        return tally(threads, JOB_TIMEOUT);
    }

    long tally(int threads, Duration timeout) throws Exception {
        totals.clear();
        heldCases.reset();
        warnings.clear();
        processAllFiles(threads, timeout);
        return grandTotal();
    }

    // Orchestration: one task per file on a fixed pool. A failed file, or a job that runs
    // past the timeout, fails the whole run instead of leaving a quietly short total.
    void processAllFiles(int threads, Duration timeout) throws Exception {
        List<Callable<Void>> tasks = new ArrayList<>();
        for (Path f : listData()) tasks.add(() -> { processFile(f); return null; });
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            // invokeAll waits for every task and cancels any still running at the timeout.
            for (Future<Void> result : pool.invokeAll(tasks, timeout.toNanos(), TimeUnit.NANOSECONDS)) {
                try {
                    result.get();   // rethrows a task's own failure here
                } catch (CancellationException e) {
                    throw new TimeoutException("tally did not finish within " + timeout);
                }
            }
        }
    }

    long grandTotal() {
        long grand = 0;
        for (long v : totals.values()) grand += v;
        return grand;
    }

    // Read one log file and add its records to the shared tallies.
    void processFile(Path f) throws IOException {
        try (BufferedReader r = openLog(f)) {
            String line;
            int lineNo = 0;
            while ((line = r.readLine()) != null) {
                lineNo++;
                RunRecord rec;
                try {
                    rec = RunRecord.parse(line);
                } catch (IllegalArgumentException e) {
                    throw new IllegalStateException("bad record at " + f + ":" + lineNo + ": " + line, e);
                }
                apply(rec);
            }
        }
    }

    // The only place that decides how each kind of record is counted. This switch has no
    // "default" on purpose: RunRecord is sealed, so adding a new kind of record (e.g. Rework)
    // makes this method fail to compile until its counting rule is written here.
    void apply(RunRecord rec) {
        switch (rec) {
            case RunRecord.Standard s ->
                totals.merge(s.line(), s.cases(), Long::sum);
            case RunRecord.QualityHold h -> {
                heldCases.add(h.cases());
                warnings.add("Held: " + h.cases() + " cases on " + h.line() + ", run " + h.id());
            }
        }
    }

    // One kind of production run per implementation. "sealed" tells the compiler the full list.
    sealed interface RunRecord {
        String line();
        String id();
        long cases();

        record Standard(String line, String id, long cases) implements RunRecord {}
        record QualityHold(String line, String id, long cases) implements RunRecord {}

        // Turns one log line into a record. Each line is: line, run id, type, cases.
        // An unknown type name is an error, never skipped, so a new kind of record in the
        // logs cannot be silently left out of the totals. The type is checked before the
        // count, so a bad count on an unknown type reports the unknown type.
        static RunRecord parse(String text) {
            String[] p = text.split(",", -1);
            if (p.length != 4) {
                throw new IllegalArgumentException("expected 4 fields but found " + p.length);
            }
            return switch (p[2]) {
                case "STANDARD" -> new Standard(p[0], p[1], Long.parseLong(p[3]));
                case "QUALITY_HOLD" -> new QualityHold(p[0], p[1], Long.parseLong(p[3]));
                default -> throw new IllegalArgumentException("unknown record type: " + p[2]);
            };
        }
    }

    void runOnce() throws Exception {
        long grand = tally(8);
        System.out.println("Shippable cases per line:");
        new TreeMap<>(totals).forEach((k, v) -> System.out.println("  " + k + ": " + v));
        System.out.println("Held cases: " + heldCases.sum() + " (" + warnings.size() + " held runs)");
        System.out.println("Grand shippable total: " + grand);
    }

    // ---------------------------------------------------------------- files

    static BufferedReader openLog(Path f) throws IOException {
        READERS_OPENED.incrementAndGet();
        return new BufferedReader(new FileReader(f.toFile())) {
            @Override public void close() throws IOException {
                READERS_CLOSED.incrementAndGet();
                super.close();
            }
        };
    }

    static List<Path> listData() throws IOException {
        List<Path> out = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(DATA, "*.log")) {
            for (Path p : ds) out.add(p);
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }

    // ---------------------------------------------------------------- stress

    // Repeats the job and compares each result with data/EXPECTED.txt
    // (grand total, held cases, number of held-run notes).
    static void stress(int runs, int threads) throws Exception {
        String[] e = Files.readString(DATA.resolve("EXPECTED.txt")).trim().split(",");
        long expGrand = Long.parseLong(e[0]), expHeld = Long.parseLong(e[1]);
        int expWarnings = Integer.parseInt(e[2]);
        AtomicInteger crashedWorkers = new AtomicInteger();
        Thread.setDefaultUncaughtExceptionHandler((t, ex) -> {
            crashedWorkers.incrementAndGet();
            System.err.println("worker thread " + t.getName() + " crashed:");
            ex.printStackTrace();
        });
        READERS_OPENED.set(0);
        READERS_CLOSED.set(0);
        int wrong = 0, crashedRuns = 0, shown = 0;
        for (int i = 0; i < runs; i++) {
            int before = crashedWorkers.get();
            BatchTally job = new BatchTally();
            long grand = job.tally(threads);
            boolean crashed = crashedWorkers.get() > before;
            boolean bad = grand != expGrand || job.heldCases.sum() != expHeld || job.warnings.size() != expWarnings;
            if (crashed) crashedRuns++;
            if (bad) wrong++;
            if ((crashed || bad) && shown++ < 10) {
                System.out.println("run " + i + ": grand " + grand + " (expected " + expGrand + "), held cases "
                        + job.heldCases.sum() + " (expected " + expHeld + "), held-run notes " + job.warnings.size()
                        + " (expected " + expWarnings + ")" + (crashed ? ", a worker thread crashed" : ""));
            }
        }
        System.out.println("--- " + runs + " runs on " + threads + " threads: " + wrong + " wrong, "
                + crashedRuns + " with a crashed worker, " + (runs - wrong) + " correct");
        System.out.println("--- log readers opened: " + READERS_OPENED.get() + ", closed: " + READERS_CLOSED.get());
    }
}
