import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeoutException;

// Dependency-free tests for BatchTally. Exit code 0 = all passed, 1 = something failed.
// Run from the repo root (one classpath entry, so the same commands work on every OS):
//   javac -d target/classes src/main/java/*.java
//   javac -cp target/classes -d target/classes src/test/java/BatchTallyTest.java
//   java -cp target/classes BatchTallyTest
// The load test runs this many tallies per thread count (default 5; raise it for a longer soak):
//   java -Dtally.test.runs=20 -cp target/classes BatchTallyTest
public class BatchTallyTest {

    private static final int[] THREAD_COUNTS = {1, 2, 8, 16, 32};

    private final int loadRuns = Integer.getInteger("tally.test.runs", 5);
    private int checks = 0;
    private int failures = 0;

    public static void main(String[] args) throws Exception {
        BatchTallyTest t = new BatchTallyTest();
        t.totalsAreCorrectUnderLoad();
        t.everyReaderIsClosed();
        t.countingRules();
        t.badInputFailsLoudly();
        t.timeoutIsReportedAsTimeout();
        System.out.println(t.checks + " checks, " + t.failures + " failed");
        System.exit(t.failures == 0 ? 0 : 1);
    }

    // The core promise: same answer on every run, whatever the thread count.
    void totalsAreCorrectUnderLoad() throws Exception {
        String[] e = Files.readString(BatchTally.DATA.resolve("EXPECTED.txt")).trim().split(",");
        long expGrand = Long.parseLong(e[0]), expHeld = Long.parseLong(e[1]);
        int expNotes = Integer.parseInt(e[2]);
        for (int threads : THREAD_COUNTS) {
            int bad = 0;
            for (int i = 0; i < loadRuns; i++) {
                BatchTally job = new BatchTally();
                long grand = job.tally(threads);
                if (grand != expGrand || job.heldCases.sum() != expHeld || job.warnings.size() != expNotes) bad++;
            }
            check(bad == 0, loadRuns + " runs on " + threads + " threads all match the expected totals (" + bad + " wrong)");
        }
    }

    // Leak guard: every reader that was opened must have been closed.
    void everyReaderIsClosed() throws Exception {
        BatchTally.READERS_OPENED.set(0);
        BatchTally.READERS_CLOSED.set(0);
        new BatchTally().tally(8);
        int files = BatchTally.listData().size();
        check(BatchTally.READERS_OPENED.get() == files, "one reader opened per file (" + files + ")");
        check(BatchTally.READERS_OPENED.get() == BatchTally.READERS_CLOSED.get(),
                "readers opened == closed (" + BatchTally.READERS_OPENED.get() + "/" + BatchTally.READERS_CLOSED.get() + ")");
    }

    // The counting rule for each kind of record.
    void countingRules() {
        BatchTally job = new BatchTally();
        job.apply(new BatchTally.RunRecord.Standard("LINE_A", "r1", 100));
        job.apply(new BatchTally.RunRecord.Standard("LINE_A", "r2", 50));
        job.apply(new BatchTally.RunRecord.QualityHold("LINE_A", "r3", 70));
        job.apply(new BatchTally.RunRecord.QualityHold("LINE_A", "r3", 70)); // same note twice
        check(job.totals.get("LINE_A") == 150, "standard cases add to the line total");
        check(job.heldCases.sum() == 140, "held cases add to the held total and not to the line total");
        check(job.warnings.size() == 1, "an identical held-run note is kept once");
    }

    void badInputFailsLoudly() throws Exception {
        check(rejectedWith("LINE_A,r1,REWORK,10", "unknown record type: REWORK"), "unknown record type is rejected");
        check(rejectedWith("LINE_A,r1,STANDARD,abc", ""), "non-numeric case count is rejected");
        check(rejectedWith("LINE_A,r1,STANDARD", "expected 4 fields but found 3"), "a short line reports the field count");
        check(rejectedWith("LINE_A,r1,STANDARD,5,extra", "expected 4 fields but found 5"), "a long line reports the field count");
        check(rejectedWith("LINE_A,r1,REWORK,abc", "unknown record type"), "the type is checked before the count");

        Path tmp = Files.createTempFile("bad", ".log");
        try {
            Files.writeString(tmp, "LINE_A,r1,STANDARD,5\nLINE_A,r2,STANDARD\n");
            String msg = null;
            try { new BatchTally().processFile(tmp); } catch (IllegalStateException ex) { msg = ex.getMessage(); }
            check(msg != null && msg.contains(":2:"), "a bad line fails the file and names line 2");
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    // A job that runs past its time limit must say so, not report a cancelled task as a failure.
    void timeoutIsReportedAsTimeout() throws Exception {
        boolean timedOut = false;
        try { new BatchTally().tally(8, Duration.ofNanos(1)); } catch (TimeoutException ex) { timedOut = true; }
        check(timedOut, "a job past its time limit fails with a TimeoutException");
    }

    // True if parsing this line throws an IllegalArgumentException whose message contains the given text.
    static boolean rejectedWith(String line, String messagePart) {
        try {
            BatchTally.RunRecord.parse(line);
            return false;
        } catch (IllegalArgumentException ex) {
            return ex.getMessage() != null && ex.getMessage().contains(messagePart);
        }
    }

    private void check(boolean ok, String what) {
        checks++;
        if (!ok) failures++;
        System.out.println((ok ? "PASS  " : "FAIL  ") + what);
    }
}
