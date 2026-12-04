import java.nio.file.*;
import java.util.concurrent.atomic.AtomicInteger;

// Dependency-free tests for BatchTally. Exit code 0 = all passed, 1 = something failed.
// Run (from the repo root):
//   javac -d target/classes src/main/java/BatchTally.java
//   javac -cp target/classes -d target/test-classes src/test/java/BatchTallyTest.java
//   java -cp "target/classes;target/test-classes" BatchTallyTest      (use ':' instead of ';' on Linux/macOS)
public class BatchTallyTest {

    static final AtomicInteger FAILURES = new AtomicInteger();
    static int checks = 0;

    public static void main(String[] args) throws Exception {
        totalsAreCorrectUnderLoad();
        everyReaderIsClosed();
        countingRules();
        badInputFailsLoudly();
        System.out.println(checks + " checks, " + FAILURES.get() + " failed");
        System.exit(FAILURES.get() == 0 ? 0 : 1);
    }

    // The core promise: same answer on every run, whatever the thread count.
    static void totalsAreCorrectUnderLoad() throws Exception {
        String[] e = Files.readString(BatchTally.DATA.resolve("EXPECTED.txt")).trim().split(",");
        long expGrand = Long.parseLong(e[0]), expHeld = Long.parseLong(e[1]);
        int expNotes = Integer.parseInt(e[2]);
        for (int threads : new int[] {1, 2, 8, 16, 32}) {
            int bad = 0;
            for (int i = 0; i < 20; i++) {
                BatchTally job = new BatchTally();
                long grand = job.tally(threads);
                if (grand != expGrand || job.heldCases.sum() != expHeld || job.warnings.size() != expNotes) bad++;
            }
            check(bad == 0, "20 runs on " + threads + " threads all match the expected totals (" + bad + " wrong)");
        }
    }

    // Leak guard: every reader that was opened must have been closed.
    static void everyReaderIsClosed() throws Exception {
        BatchTally.READERS_OPENED.set(0);
        BatchTally.READERS_CLOSED.set(0);
        new BatchTally().tally(8);
        check(BatchTally.READERS_OPENED.get() == BatchTally.FILES, "one reader opened per file");
        check(BatchTally.READERS_OPENED.get() == BatchTally.READERS_CLOSED.get(),
                "readers opened == closed (" + BatchTally.READERS_OPENED.get() + "/" + BatchTally.READERS_CLOSED.get() + ")");
    }

    // The counting rule for each kind of record.
    static void countingRules() {
        BatchTally job = new BatchTally();
        job.apply(new BatchTally.RunRecord.Standard("LINE_A", "r1", 100));
        job.apply(new BatchTally.RunRecord.Standard("LINE_A", "r2", 50));
        job.apply(new BatchTally.RunRecord.QualityHold("LINE_A", "r3", 70));
        job.apply(new BatchTally.RunRecord.QualityHold("LINE_A", "r3", 70)); // same note twice
        check(job.totals.get("LINE_A") == 150, "standard cases add to the line total");
        check(job.heldCases.sum() == 140, "held cases add to the held total and not to the line total");
        check(job.warnings.size() == 1, "an identical held-run note is kept once");
    }

    static void badInputFailsLoudly() throws Exception {
        check(throwsIllegalArgument("LINE_A,r1,REWORK,10"), "unknown record type is rejected");
        check(throwsIllegalArgument("LINE_A,r1,STANDARD,abc"), "non-numeric case count is rejected");
        Path tmp = Files.createTempFile("bad", ".log");
        try {
            Files.writeString(tmp, "LINE_A,r1,STANDARD,5\nLINE_A,r2,STANDARD\n");
            String msg = null;
            try { new BatchTally().processFile(tmp); } catch (IllegalStateException ex) { msg = ex.getMessage(); }
            check(msg != null && msg.contains(":2:"), "a short line fails the file and names line 2");
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static boolean throwsIllegalArgument(String line) {
        try { BatchTally.RunRecord.parse(line); return false; }
        catch (IllegalArgumentException ex) { return true; }
    }

    static void check(boolean ok, String what) {
        checks++;
        if (!ok) FAILURES.incrementAndGet();
        System.out.println((ok ? "PASS  " : "FAIL  ") + what);
    }
}
