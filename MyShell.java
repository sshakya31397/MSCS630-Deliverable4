import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.concurrent.TimeUnit;

/**
 * Minimal-but-complete Java shell for Deliverable 1.
 * Features:
 * - Built-ins: cd, pwd, exit, echo, clear, ls, cat, mkdir, rmdir, rm, touch,
 * kill, jobs, fg, bg
 * - External commands (foreground and background using &)
 * - Job table with job ids, pid, status, command line, per-job log file for
 * background jobs
 * - Unix-only STOP/CONT support for bg/fg on STOPPED jobs
 *
 * Tested with Java 11+. Platform notes:
 * - Unix (Linux/macOS): bg/fg can try SIGCONT via `kill -CONT <pid>`.
 * - Windows: bg/fg can only wait on RUNNING jobs; STOPPED not supported.
 */
public class MyShell {

    private final AuthManager auth;
    private final PermissionManager perm;

    // ==== Types and State ====
    enum JobStatus {
        RUNNING, STOPPED, DONE
    }

    static final class Job {
        final int jobId;
        final long pid;
        final Process process;
        final String commandLine;
        volatile JobStatus status;
        final Instant startTime;
        final Path logFile; // for background output (may be null for foreground)

        Job(int jobId, Process process, String commandLine, JobStatus status, Path logFile) {
            this.jobId = jobId;
            this.process = process;
            this.pid = safePid(process);
            this.commandLine = commandLine;
            this.status = status;
            this.startTime = Instant.now();
            this.logFile = logFile;
        }

        private static long safePid(Process p) {
            try {
                return p.pid(); // Java 9+
            } catch (Throwable t) {
                return -1L;
            }
        }
    }

    static final class JobTable {
        private final Map<Integer, Job> byId = new ConcurrentHashMap<>();
        private final Map<Long, Integer> idByPid = new ConcurrentHashMap<>();
        private final AtomicInteger nextId = new AtomicInteger(1);

        int add(Job j) {
            byId.put(j.jobId, j);
            if (j.pid > 0)
                idByPid.put(j.pid, j.jobId);
            return j.jobId;
        }

        int newJobId() {
            return nextId.getAndIncrement();
        }

        Job getById(int id) {
            return byId.get(id);
        }

        Job getByPid(long pid) {
            Integer id = idByPid.get(pid);
            return id == null ? null : byId.get(id);
        }

        Collection<Job> all() {
            return byId.values();
        }

        void remove(int id) {
            Job j = byId.remove(id);
            if (j != null && j.pid > 0)
                idByPid.remove(j.pid);
        }

        void cleanupDone() {
            // keep DONE jobs so they show up once in `jobs`; remove older DONE if desired
        }
    }

    private Path cwd; // current working directory (shell state)
    private final JobTable jobs; // background jobs
    private final boolean isUnix; // simple OS check

    public MyShell() {
        this.cwd = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        this.jobs = new JobTable();
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        this.isUnix = !(os.contains("win"));

        // NEW
        this.auth = new AuthManager();
        this.perm = new PermissionManager(cwd);
    }

    // ==== Entry point ====
    public static void main(String[] args) throws Exception {
        MyShell shell = new MyShell();
        shell.repl();
    }

    // ==== REPL ====
    public void repl() {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(System.in))) {

            // NEW: force login first
            while (!auth.isLoggedIn()) {
                System.out.print("Username: ");
                String u = br.readLine();
                if (u == null)
                    return;
                System.out.print("Password: ");
                String p = br.readLine();
                if (!auth.login(u.trim(), p == null ? "" : p)) {
                    System.out.println("login failed");
                }
            }

            while (true) {
                System.out.print(prompt());
                String line = br.readLine();
                if (line == null)
                    break; // EOF (Ctrl-D)
                line = line.trim();
                if (line.isEmpty())
                    continue;

                // support background flag like before
                boolean background = false;
                if (line.endsWith("&")) {
                    background = true;
                    line = line.substring(0, line.length() - 1).trim();
                }

                // NEW: pipeline detection (we only support foreground for pipelines)
                if (line.contains("|")) {
                    if (background) {
                        System.out.println("pipelines cannot run in background (not supported)");
                        continue;
                    }
                    try {
                        runPipeline(line);
                    } catch (Exception ex) {
                        System.out.println("pipeline error: " + ex.getMessage());
                    }
                    continue;
                }

                List<String> tokens = tokenize(line);
                if (tokens.isEmpty())
                    continue;
                String cmd = tokens.get(0);

                try {
                    if (handleBuiltin(cmd, tokens, background)) {
                        continue; // handled in-process
                    }
                    // external command
                    runExternal(tokens, line, background);
                } catch (ShellExit e) {
                    System.out.println("bye");
                    return;
                } catch (Exception ex) {
                    System.out.println("error: " + ex.getMessage());
                }
            }
        } catch (IOException ioe) {
            System.out.println("fatal: " + ioe.getMessage());
        }
    }

    private String prompt() {
        String user = auth.isLoggedIn() ? auth.current().username : "guest";
        return user + "@" + cwd + " $ ";
    }

    // ==== Parsing ====
    // Very simple tokenizer supporting "double quotes" and 'single quotes'
    private static List<String> tokenize(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inSingle = false, inDouble = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                continue;
            }
            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                continue;
            }
            if (!inSingle && !inDouble && Character.isWhitespace(c)) {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0)
            out.add(cur.toString());
        return out;
    }

    // ==== Built-ins ====
    private static final class ShellExit extends RuntimeException {
    }

    private boolean handleBuiltin(String cmd, List<String> tokens, boolean background) throws IOException {
        switch (cmd) {
            case "cd":
                return bi_cd(tokens);
            case "pwd":
                return bi_pwd(tokens);
            case "exit":
                return bi_exit(tokens);
            case "echo":
                return bi_echo(tokens);
            case "clear":
                return bi_clear(tokens);
            case "ls":
                return bi_ls(tokens);
            case "cat":
                return bi_cat(tokens);
            case "mkdir":
                return bi_mkdir(tokens);
            case "rmdir":
                return bi_rmdir(tokens);
            case "rm":
                return bi_rm(tokens);
            case "touch":
                return bi_touch(tokens);
            case "kill":
                return bi_kill(tokens);
            case "jobs":
                return bi_jobs(tokens);
            case "fg":
                return bi_fg(tokens);
            case "bg":
                return bi_bg(tokens);
            case "rr":
                return bi_rr(tokens); // round robin scheduling
            case "priority":
                return bi_priority(tokens); // priority scheduling
            case "mem":
                return bi_mem(tokens); // memory: paging + FIFO/LRU
            case "pc":
                return bi_pc(tokens); // producer-consumer sync demo

            case "login":
                return bi_login(tokens);
            case "logout":
                return bi_logout(tokens);
            case "whoami":
                return bi_whoami(tokens);
            case "grep":
                return bi_grep(tokens); // minimal built-in for pipes
            case "sort":
                return bi_sort(tokens);
            default:
                return false;
        }
    }

    private boolean bi_cat(List<String> t) {
        if (t.size() != 2) {
            System.out.println("usage: cat <filename>");
            return true;
        }
        Path f = cwd.resolve(t.get(1)).normalize();

        // READ CHECK
        if (!perm.canRead(auth.current(), f)) {
            System.out.println("Permission denied: " + f);
            return true;
        }

        try {
            if (!Files.exists(f) || !Files.isRegularFile(f)) {
                System.out.println("cat: no such file: " + t.get(1));
                return true;
            }
            System.out.print(Files.readString(f, java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            System.out.println("cat: " + e.getMessage());
        }
        return true;
    }

    private boolean bi_cd(List<String> t) {
        if (t.size() == 1) {
            cwd = Paths.get(System.getProperty("user.home")).toAbsolutePath().normalize();
            return true;
        }
        // Join tokens after 'cd' into a single path (handles spaces in folder names)
        String targetPath = String.join(" ", t.subList(1, t.size()));
        Path p = cwd.resolve(targetPath).normalize();
        if (Files.isDirectory(p)) {
            cwd = p;
        } else {
            System.out.println("cd: no such directory: " + targetPath);
        }
        return true;
    }

    private boolean bi_pwd(List<String> t) {
        System.out.println(cwd);
        return true;
    }

    private boolean bi_exit(List<String> t) {
        throw new ShellExit();
    }

    private boolean bi_echo(List<String> t) {
        if (t.size() == 1) {
            System.out.println();
        } else {
            String raw = String.join(" ", t.subList(1, t.size()));
            System.out.print(unescape(raw));
            if (!raw.endsWith("\\c"))
                System.out.println(); // optional: keep auto newline
        }
        return true;
    }

    private boolean bi_clear(List<String> t) {
        // ANSI clear
        System.out.print("\033[H\033[2J");
        System.out.flush();
        return true;
    }

    private boolean bi_ls(List<String> t) {
        Path dir = cwd;
        if (t.size() > 1)
            dir = cwd.resolve(t.get(1)).normalize();

        // READ CHECK
        if (!perm.canRead(auth.current(), dir)) {
            System.out.println("Permission denied: " + dir);
            return true;
        }

        try {
            if (!Files.exists(dir)) {
                System.out.println("ls: no such file or directory: " + dir);
                return true;
            }
            if (Files.isRegularFile(dir)) {
                System.out.println(dir.getFileName().toString());
                return true;
            }
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
                List<String> names = new ArrayList<>();
                for (Path p : ds)
                    names.add(p.getFileName().toString());
                names.sort(String.CASE_INSENSITIVE_ORDER);
                for (String n : names)
                    System.out.println(n);
            }
        } catch (IOException e) {
            System.out.println("ls: " + e.getMessage());
        }
        return true;
    }

    private boolean bi_mkdir(List<String> t) {
        if (t.size() != 2) {
            System.out.println("usage: mkdir <dir>");
            return true;
        }
        Path d = cwd.resolve(t.get(1)).normalize();

        // PERMISSION CHECK (write on the directory being created)
        if (!perm.canWrite(auth.current(), d)) {
            System.out.println("Permission denied: " + d);
            return true;
        }

        try {
            Files.createDirectories(d);
            perm.onCreate(auth.current(), d, true);
        } catch (IOException e) {
            System.out.println("mkdir: " + e.getMessage());
        }
        return true;
    }

    private boolean bi_rmdir(List<String> t) {
        if (t.size() != 2) {
            System.out.println("usage: rmdir <dir>");
            return true;
        }
        Path d = cwd.resolve(t.get(1)).normalize();

        // PERMISSION CHECK (write)
        if (!perm.canWrite(auth.current(), d)) {
            System.out.println("Permission denied: " + d);
            return true;
        }

        try {
            if (!Files.isDirectory(d)) {
                System.out.println("rmdir: not a directory: " + t.get(1));
                return true;
            }
            Files.delete(d); // will throw if not empty
        } catch (IOException e) {
            System.out.println("rmdir: " + e.getMessage());
        }
        return true;
    }

    private boolean bi_rm(List<String> t) {
        if (t.size() != 2) {
            System.out.println("usage: rm <file>");
            return true;
        }
        Path f = cwd.resolve(t.get(1)).normalize();

        // PERMISSION CHECK (write)
        if (!perm.canWrite(auth.current(), f)) {
            System.out.println("Permission denied: " + f);
            return true;
        }

        try {
            if (!Files.exists(f) || !Files.isRegularFile(f)) {
                System.out.println("rm: no such file: " + t.get(1));
                return true;
            }
            Files.delete(f);
        } catch (IOException e) {
            System.out.println("rm: " + e.getMessage());
        }
        return true;
    }

    private boolean bi_touch(List<String> t) {
        if (t.size() != 2) {
            System.out.println("usage: touch <filename>");
            return true;
        }
        Path f = cwd.resolve(t.get(1)).normalize();

        // PERMISSION CHECK (write)
        if (!perm.canWrite(auth.current(), f)) {
            System.out.println("Permission denied: " + f);
            return true;
        }

        try {
            if (Files.exists(f)) {
                // update mtime
                Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.from(java.time.Instant.now()));
            } else {
                // create new file and record ownership
                Files.createDirectories(f.getParent() == null ? cwd : f.getParent());
                Files.createFile(f);
                perm.onCreate(auth.current(), f, false);
            }
        } catch (IOException e) {
            System.out.println("touch: " + e.getMessage());
        }
        return true;
    }

    private boolean bi_kill(List<String> t) {
        if (t.size() < 2) {
            System.out.println("usage: kill <pid>");
            return true;
        }
        long pid;
        try {
            pid = Long.parseLong(t.get(1));
        } catch (NumberFormatException nfe) {
            System.out.println("kill: pid must be a number");
            return true;
        }

        Job j = jobs.getByPid(pid);
        boolean terminated = false;

        if (j != null) {
            try {
                // Ask nicely first
                j.process.destroy(); // returns void
                terminated = j.process.waitFor(300, java.util.concurrent.TimeUnit.MILLISECONDS);

                // If still alive, force kill
                if (!terminated && j.process.isAlive()) {
                    j.process.destroyForcibly(); // returns Process
                    terminated = j.process.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS);
                }

                if (terminated) {
                    j.status = JobStatus.DONE;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        } else if (isUnix) {
            // Fallback for unknown pids on Unix
            try {
                Process p = new ProcessBuilder("kill", "-TERM", Long.toString(pid)).start();
                p.waitFor();
                terminated = (p.exitValue() == 0);
            } catch (Exception ignored) {
            }
        }

        if (!terminated) {
            System.out.println("kill: could not terminate pid " + pid);
        }
        return true;
    }

    private boolean bi_jobs(List<String> t) {
        List<Job> list = new ArrayList<>(jobs.all());
        list.sort(Comparator.comparingInt(j -> j.jobId));
        for (Job j : list) {
            System.out.printf("[%d] %d %s  %s%n", j.jobId, j.pid, j.status, j.commandLine);
        }
        return true;
    }

    private boolean bi_fg(List<String> t) {
        if (t.size() < 2) {
            System.out.println("usage: fg <job_id>");
            return true;
        }
        int id;
        try {
            id = Integer.parseInt(t.get(1));
        } catch (NumberFormatException nfe) {
            System.out.println("fg: job_id must be a number");
            return true;
        }
        Job j = jobs.getById(id);
        if (j == null) {
            System.out.println("fg: no such job " + id);
            return true;
        }
        // If STOPPED and on Unix, try to continue
        if (j.status == JobStatus.STOPPED && isUnix && j.pid > 0) {
            try {
                new ProcessBuilder("kill", "-CONT", Long.toString(j.pid)).inheritIO().start().waitFor();
                j.status = JobStatus.RUNNING;
            } catch (Exception e) {
                System.out.println("fg: could not continue job " + id + " (needs Unix)");
                return true;
            }
        }
        // Wait in foreground
        try {
            int code = j.process.waitFor();
            j.status = JobStatus.DONE;
            System.out.println("exit code: " + code);
        } catch (InterruptedException e) {
            System.out.println("fg: interrupted");
        }
        return true;
    }

    private boolean bi_bg(List<String> t) {
        if (t.size() < 2) {
            System.out.println("usage: bg <job_id>");
            return true;
        }
        int id;
        try {
            id = Integer.parseInt(t.get(1));
        } catch (NumberFormatException nfe) {
            System.out.println("bg: job_id must be a number");
            return true;
        }
        Job j = jobs.getById(id);
        if (j == null) {
            System.out.println("bg: no such job " + id);
            return true;
        }
        if (j.status != JobStatus.STOPPED) {
            System.out.println("bg: job " + id + " is not stopped");
            return true;
        }
        if (!isUnix || j.pid <= 0) {
            System.out.println("bg: resume requires Unix STOP/CONT support");
            return true;
        }
        try {
            new ProcessBuilder("kill", "-CONT", Long.toString(j.pid)).inheritIO().start().waitFor();
            j.status = JobStatus.RUNNING;
            System.out.printf("[%d] %d %s  %s%n", j.jobId, j.pid, j.status, j.commandLine);
        } catch (Exception e) {
            System.out.println("bg: failed to resume job " + id);
        }
        return true;
    }

    private boolean bi_rr(List<String> t) {
        if (t.size() < 2) {
            System.out.println("usage: rr <quantum_ticks>");
            System.out.println("example: rr 2   (each tick = 100 ms)");
            return true;
        }
        int quantum = parsePositiveInt(t.get(1), 1);
        List<SimProcess> procs = demoProcesses(); // you can swap to your own set
        Scheduler.runRoundRobin(procs, quantum, 100); // tick = 100 ms
        return true;
    }

    private boolean bi_priority(List<String> t) {
        int tickMs = (t.size() >= 2) ? parsePositiveInt(t.get(1), 100) : 100;
        List<SimProcess> procs = demoProcesses();
        Scheduler.runPreemptivePriority(procs, tickMs);
        return true;
    }

    private static int parsePositiveInt(String s, int fallback) {
        try {
            int v = Integer.parseInt(s);
            return v > 0 ? v : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    // simple demo set; change as you like for screenshots
    private List<SimProcess> demoProcesses() {
        List<SimProcess> list = new ArrayList<>();
        // pid, burst, priority (1=highest), arrival
        list.add(new SimProcess(1, 5, 2, 0)); // needs 5 ticks
        list.add(new SimProcess(2, 3, 1, 0)); // higher priority
        list.add(new SimProcess(3, 8, 3, 2)); // arrives at time 2
        return list;
    }

    // ---- Deliverable 3: Memory & Synchronization built-ins ----

    // usage: mem fifo [frames] OR mem lru [frames]
    // example: mem fifo 3
    private boolean bi_mem(List<String> t) {
        if (t.size() < 2) {
            System.out.println("usage: mem <fifo|lru> [num_frames]");
            System.out.println("example: mem fifo 3");
            return true;
        }
        String algoStr = t.get(1).toLowerCase(Locale.ROOT);
        MemoryManager.Algorithm algo;
        if (algoStr.equals("fifo"))
            algo = MemoryManager.Algorithm.FIFO;
        else if (algoStr.equals("lru"))
            algo = MemoryManager.Algorithm.LRU;
        else {
            System.out.println("mem: algorithm must be fifo or lru");
            return true;
        }

        int frames = 3; // default
        if (t.size() >= 3) {
            try {
                frames = Math.max(1, Integer.parseInt(t.get(2)));
            } catch (NumberFormatException ignored) {
            }
        }

        // Demo: mixed reference string across two "processes" (P1, P2)
        // You can change this for your screenshots.
        List<MemoryManager.PageRef> refs = new ArrayList<>();
        // pid, page
        refs.add(new MemoryManager.PageRef(1, 2));
        refs.add(new MemoryManager.PageRef(2, 4));
        refs.add(new MemoryManager.PageRef(1, 3));
        refs.add(new MemoryManager.PageRef(1, 2));
        refs.add(new MemoryManager.PageRef(2, 1));
        refs.add(new MemoryManager.PageRef(1, 5));
        refs.add(new MemoryManager.PageRef(2, 4));
        refs.add(new MemoryManager.PageRef(1, 3));
        refs.add(new MemoryManager.PageRef(2, 2));
        refs.add(new MemoryManager.PageRef(1, 1));

        MemoryManager.run(refs, frames, algo, 150); // 150ms per step so it’s readable
        return true;
    }

    // usage: pc [producers] [consumers] [items_each] [buffer_size]
    // example: pc 2 2 5 4
    private boolean bi_pc(List<String> t) {
        int producers = 1, consumers = 1, itemsEach = 5, bufSize = 4;
        try {
            if (t.size() >= 2)
                producers = Math.max(1, Integer.parseInt(t.get(1)));
        } catch (NumberFormatException ignored) {
        }
        try {
            if (t.size() >= 3)
                consumers = Math.max(1, Integer.parseInt(t.get(2)));
        } catch (NumberFormatException ignored) {
        }
        try {
            if (t.size() >= 4)
                itemsEach = Math.max(1, Integer.parseInt(t.get(3)));
        } catch (NumberFormatException ignored) {
        }
        try {
            if (t.size() >= 5)
                bufSize = Math.max(1, Integer.parseInt(t.get(4)));
        } catch (NumberFormatException ignored) {
        }

        System.out.println("=== Producer-Consumer Demo ===");
        System.out.printf("producers=%d, consumers=%d, itemsEach=%d, bufferSize=%d%n",
                producers, consumers, itemsEach, bufSize);

        ProducerConsumerDemo demo = new ProducerConsumerDemo(bufSize, producers, consumers, itemsEach);
        demo.start();
        demo.awaitFinish(); // block until all threads finish
        System.out.println("Producer-Consumer finished.");
        return true;
    }

    // ==== External commands ====
    private void runExternal(List<String> tokens, String originalLine, boolean background)
            throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(tokens);
        pb.directory(cwd.toFile());

        if (background) {
            int jobId = jobs.newJobId();
            Path logsDir = cwd.resolve(".myshell-logs");
            Files.createDirectories(logsDir);
            Path logFile = logsDir.resolve("job-" + jobId + ".log");
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
            pb.redirectError(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
            Process p = pb.start();
            Job j = new Job(jobId, p, originalLine + " &", JobStatus.RUNNING, logFile);
            jobs.add(j);

            // Attach watcher to mark DONE and print a completion notice
            p.onExit().thenRun(() -> {
                j.status = JobStatus.DONE;
                System.out.printf("%n[%d] %d DONE  %s (see %s)%n", j.jobId, j.pid, j.commandLine, j.logFile);
                System.out.print(prompt());
                System.out.flush();
            });

            System.out.printf("[%d] %d RUNNING  %s (output -> %s)%n", jobId, j.pid, j.commandLine, logFile);
        } else {
            pb.inheritIO();
            Process p = pb.start();
            int code = p.waitFor();
            System.out.println("exit code: " + code);
        }
    }

    // ==== Deliverable 2: Scheduling Simulation ====
    static final class SimProcess {
        final int pid;
        final int burstTime; // total CPU time required (in ticks)
        int remainingTime; // decremented as it "runs"
        final int priority; // 1 = highest priority
        final int arrivalTime; // when it becomes ready (in ticks)

        int startTime = -1; // first time scheduled
        int completionTime = -1; // when finished

        SimProcess(int pid, int burstTime, int priority, int arrivalTime) {
            this.pid = pid;
            this.burstTime = burstTime;
            this.remainingTime = burstTime;
            this.priority = priority;
            this.arrivalTime = arrivalTime;
        }

        SimProcess copy() { // to reuse the same set across different algorithms
            return new SimProcess(pid, burstTime, priority, arrivalTime);
        }
    }

    static final class Scheduler {

        // Round Robin with fixed quantum (in ticks). tickMillis controls wall-clock
        // speed.
        static void runRoundRobin(List<SimProcess> original, int quantum, int tickMillis) {
            System.out.println("=== Round Robin (quantum=" + quantum + " ticks, 1 tick=" + tickMillis + " ms) ===");
            // copy so we don't mutate caller state
            List<SimProcess> processes = original.stream().map(SimProcess::copy).toList();

            // ready queue considering arrivals over time
            Queue<SimProcess> ready = new ArrayDeque<>();
            int time = 0;
            int finished = 0;
            int n = processes.size();

            // to simplify arrivals, keep a set of not-yet-arrived
            List<SimProcess> notArrived = new ArrayList<>(processes);

            while (finished < n) {
                // move newly arrived to ready
                for (Iterator<SimProcess> it = notArrived.iterator(); it.hasNext();) {
                    SimProcess p = it.next();
                    if (p.arrivalTime <= time) {
                        ready.offer(p);
                        it.remove();
                    }
                }

                if (ready.isEmpty()) {
                    // idle tick
                    System.out.println("Time " + time + ": CPU idle");
                    sleep(tickMillis);
                    time += 1;
                    continue;
                }

                SimProcess p = ready.poll();
                if (p.startTime == -1)
                    p.startTime = time;

                int slice = Math.min(quantum, p.remainingTime);
                System.out.println("Time " + time + ": P" + p.pid + " runs for " + slice + " tick(s)");

                // run per tick so arrivals can happen in between
                for (int i = 0; i < slice; i++) {
                    sleep(tickMillis);
                    time += 1;
                    p.remainingTime -= 1;

                    // bring in any arrivals at this exact time
                    for (Iterator<SimProcess> it = notArrived.iterator(); it.hasNext();) {
                        SimProcess a = it.next();
                        if (a.arrivalTime <= time) {
                            ready.offer(a);
                            it.remove();
                        }
                    }

                    if (p.remainingTime == 0)
                        break;
                }

                if (p.remainingTime == 0) {
                    p.completionTime = time;
                    finished += 1;
                    System.out.println("P" + p.pid + " completed at t=" + time);
                } else {
                    // quantum expired: requeue
                    ready.offer(p);
                }
            }

            printMetrics(processes);
        }

        // Preemptive Priority (lower number = higher priority). tickMillis controls
        // wall-clock speed.
        static void runPreemptivePriority(List<SimProcess> original, int tickMillis) {
            System.out.println("=== Preemptive Priority (1 = highest, tick=" + tickMillis + " ms) ===");
            List<SimProcess> processes = original.stream().map(SimProcess::copy).toList();
            int n = processes.size();
            int finished = 0;
            int time = 0;

            // not yet arrived list
            List<SimProcess> notArrived = new ArrayList<>(processes);

            // ready queue by priority, FCFS tie-break using arrival then pid
            PriorityQueue<SimProcess> ready = new PriorityQueue<>(
                    Comparator.comparingInt((SimProcess p) -> p.priority)
                            .thenComparingInt(p -> p.arrivalTime)
                            .thenComparingInt(p -> p.pid));

            SimProcess current = null;

            while (finished < n) {
                // arrivals at current time
                for (Iterator<SimProcess> it = notArrived.iterator(); it.hasNext();) {
                    SimProcess p = it.next();
                    if (p.arrivalTime <= time) {
                        ready.offer(p);
                        it.remove();
                    }
                }

                // choose process to run (preempt if necessary)
                if (current == null && !ready.isEmpty()) {
                    current = ready.poll();
                    if (current.startTime == -1)
                        current.startTime = time;
                    System.out.println("Time " + time + ": PICK P" + current.pid + " (prio " + current.priority + ")");
                } else if (current != null && !ready.isEmpty()) {
                    SimProcess top = ready.peek();
                    // if a higher priority process is ready, preempt
                    if (top.priority < current.priority) {
                        System.out.println("Time " + time + ": PREEMPT P" + current.pid + " -> P" + top.pid);
                        ready.offer(current);
                        current = ready.poll();
                        if (current.startTime == -1)
                            current.startTime = time;
                    }
                }

                if (current == null) {
                    // CPU idle
                    System.out.println("Time " + time + ": CPU idle");
                    sleep(tickMillis);
                    time += 1;
                    continue;
                }

                // run current for one tick
                System.out.println("Time " + time + ": P" + current.pid + " runs 1 tick");
                sleep(tickMillis);
                time += 1;
                current.remainingTime -= 1;

                if (current.remainingTime == 0) {
                    current.completionTime = time;
                    System.out.println("P" + current.pid + " completed at t=" + time);
                    finished += 1;
                    current = null; // pick new next loop
                }
            }

            printMetrics(processes);
        }

        private static void printMetrics(List<SimProcess> processes) {
            double totalWT = 0, totalTAT = 0, totalRT = 0;
            System.out.println("\nPID | Burst | Prio | Arrival | Start | Complete | Waiting | Turnaround | Response");
            for (SimProcess p : processes) {
                int tat = p.completionTime - p.arrivalTime;
                int wt = tat - p.burstTime;
                int rt = p.startTime - p.arrivalTime;
                totalWT += wt;
                totalTAT += tat;
                totalRT += rt;
                System.out.printf("P%-3d %6d %6d %8d %7d %9d %9d %11d %9d%n",
                        p.pid, p.burstTime, p.priority, p.arrivalTime,
                        p.startTime, p.completionTime, wt, tat, rt);
            }
            int n = processes.size();
            System.out.printf("\nAverages -> Waiting: %.2f  Turnaround: %.2f  Response: %.2f%n",
                    totalWT / n, totalTAT / n, totalRT / n);
        }

        private static void sleep(int ms) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException ignored) {
            }
        }
    }

    // ==== Deliverable 3: Memory Management (Paging + FIFO/LRU) ====
    static final class MemoryManager {

        enum Algorithm {
            FIFO, LRU
        }

        // A page reference request from a (simulated) process
        static final class PageRef {
            final int pid;
            final int page;

            PageRef(int pid, int page) {
                this.pid = pid;
                this.page = page;
            }

            @Override
            public String toString() {
                return "P" + pid + ":page" + page;
            }
        }

        // A frame in physical memory
        static final class Frame {
            int pid = -1; // which process currently owns this frame
            int page = -1; // which page of that process
            long loadOrder = 0; // FIFO: smaller = older
            long lastUsed = 0; // LRU: larger = more recent

            boolean isFree() {
                return pid == -1;
            }

            @Override
            public String toString() {
                return isFree() ? "[free]" : "[P" + pid + ":pg" + page + "]";
            }
        }

        static final class Stats {
            int hits = 0;
            int faults = 0;

            void hit() {
                hits++;
            }

            void fault() {
                faults++;
            }
        }

        static void run(List<PageRef> sequence, int numFrames, Algorithm algo, int stepMillis) {
            System.out.println("=== Memory Paging Simulation (" + algo + "), frames=" + numFrames + " ===");

            List<Frame> frames = new ArrayList<>();
            for (int i = 0; i < numFrames; i++)
                frames.add(new Frame());
            Stats stats = new Stats();
            long clock = 0; // logical time for loadOrder/lastUsed

            for (int idx = 0; idx < sequence.size(); idx++) {
                PageRef ref = sequence.get(idx);
                clock++;

                // 1) Check for hit
                int hitIndex = find(frames, ref.pid, ref.page);
                if (hitIndex >= 0) {
                    stats.hit();
                    frames.get(hitIndex).lastUsed = clock; // update LRU recency
                    System.out.printf("Req %-10s -> HIT  in frame %d  ", ref, hitIndex);
                    printFrames(frames);
                    sleep(stepMillis);
                    continue;
                }

                // 2) Fault: try a free frame
                stats.fault();
                int freeIndex = findFree(frames);
                if (freeIndex >= 0) {
                    Frame f = frames.get(freeIndex);
                    f.pid = ref.pid;
                    f.page = ref.page;
                    f.loadOrder = clock;
                    f.lastUsed = clock;
                    System.out.printf("Req %-10s -> FAULT loaded into free frame %d  ", ref, freeIndex);
                    printFrames(frames);
                    sleep(stepMillis);
                    continue;
                }

                // 3) No free frame → replace by policy
                int victim = (algo == Algorithm.FIFO) ? chooseFIFO(frames) : chooseLRU(frames);
                Frame f = frames.get(victim);
                System.out.printf("Req %-10s -> FAULT replace frame %d (evict P%d:pg%d)  ",
                        ref, victim, f.pid, f.page);
                f.pid = ref.pid;
                f.page = ref.page;
                f.loadOrder = clock;
                f.lastUsed = clock;
                printFrames(frames);
                sleep(stepMillis);
            }

            System.out.printf("%n=== Summary: faults=%d, hits=%d, fault rate=%.2f%%%n",
                    stats.faults, stats.hits,
                    (sequence.isEmpty() ? 0.0 : (100.0 * stats.faults / sequence.size())));
        }

        private static int find(List<Frame> frames, int pid, int page) {
            for (int i = 0; i < frames.size(); i++) {
                Frame f = frames.get(i);
                if (!f.isFree() && f.pid == pid && f.page == page)
                    return i;
            }
            return -1;
        }

        private static int findFree(List<Frame> frames) {
            for (int i = 0; i < frames.size(); i++)
                if (frames.get(i).isFree())
                    return i;
            return -1;
        }

        private static int chooseFIFO(List<Frame> frames) {
            // evict the frame with the smallest loadOrder (oldest loaded)
            long best = Long.MAX_VALUE;
            int idx = 0;
            for (int i = 0; i < frames.size(); i++) {
                Frame f = frames.get(i);
                if (f.loadOrder < best) {
                    best = f.loadOrder;
                    idx = i;
                }
            }
            return idx;
        }

        private static int chooseLRU(List<Frame> frames) {
            // evict the frame with the smallest lastUsed (least recently used)
            long best = Long.MAX_VALUE;
            int idx = 0;
            for (int i = 0; i < frames.size(); i++) {
                Frame f = frames.get(i);
                if (f.lastUsed < best) {
                    best = f.lastUsed;
                    idx = i;
                }
            }
            return idx;
        }

        private static void printFrames(List<Frame> frames) {
            System.out.print("Frames: ");
            for (Frame f : frames)
                System.out.print(f + " ");
            System.out.println();
        }

        private static void sleep(int ms) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException ignored) {
            }
        }
    }

    // ==== Deliverable 3: Process Synchronization (Producer-Consumer with poison
    // pill) ====
    static final class ProducerConsumerDemo {
        private final int bufferSize;
        private final int producers;
        private final int consumers;
        private final int itemsEach;

        private final java.util.concurrent.Semaphore empty;
        private final java.util.concurrent.Semaphore full;
        private final java.util.concurrent.Semaphore mutex;

        private final java.util.concurrent.CountDownLatch producersDone;
        private static final int POISON = -1;

        private final Deque<Integer> buffer = new ArrayDeque<>();
        private final List<Thread> threads = new ArrayList<>();
        private final java.util.concurrent.atomic.AtomicInteger itemCounter = new java.util.concurrent.atomic.AtomicInteger(
                0);

        ProducerConsumerDemo(int bufferSize, int producers, int consumers, int itemsEach) {
            this.bufferSize = bufferSize;
            this.producers = producers;
            this.consumers = consumers;
            this.itemsEach = itemsEach;

            this.empty = new java.util.concurrent.Semaphore(bufferSize, true); // fair
            this.full = new java.util.concurrent.Semaphore(0, true);
            this.mutex = new java.util.concurrent.Semaphore(1, true);

            this.producersDone = new java.util.concurrent.CountDownLatch(producers);
        }

        void start() {
            // spawn producers
            for (int p = 1; p <= producers; p++) {
                final int id = p;
                Thread t = new Thread(() -> runProducer(id), "Producer-" + id);
                t.start();
                threads.add(t);
            }
            // spawn consumers
            for (int c = 1; c <= consumers; c++) {
                final int id = c;
                Thread t = new Thread(() -> runConsumer(id), "Consumer-" + id);
                t.start();
                threads.add(t);
            }

            // Coordinator inserts one POISON per consumer after all producers finish
            Thread finisher = new Thread(() -> {
                try {
                    producersDone.await();
                    for (int i = 0; i < consumers; i++) {
                        empty.acquire(); // wait for a free slot
                        mutex.acquire();
                        buffer.addLast(POISON);
                        System.out.printf("Coordinator inserted POISON | Buffer: %s%n", buffer);
                        mutex.release();
                        full.release(); // notify a consumer
                    }
                } catch (InterruptedException ignored) {
                    /* exit */ }
            }, "PC-Finisher");
            finisher.start();
            threads.add(finisher);
        }

        // call this after start() to wait for demo to finish
        void awaitFinish() {
            for (Thread t : threads) {
                try {
                    t.join();
                } catch (InterruptedException ignored) {
                }
            }
        }

        private void runProducer(int id) {
            for (int i = 0; i < itemsEach; i++) {
                try {
                    int item = itemCounter.incrementAndGet();
                    empty.acquire(); // wait for free slot
                    mutex.acquire(); // lock buffer
                    buffer.addLast(item);
                    System.out.printf("Producer %d produced item %d  | Buffer: %s%n", id, item, buffer);
                    mutex.release(); // unlock
                    full.release(); // signal item available
                    Thread.sleep(120); // simulate work
                } catch (InterruptedException ignored) {
                    break;
                }
            }
            producersDone.countDown();
        }

        private void runConsumer(int id) {
            while (true) {
                try {
                    full.acquire(); // wait for an item
                    mutex.acquire(); // lock buffer
                    Integer item = buffer.pollFirst();
                    boolean isPoison = (item != null && item.intValue() == POISON);
                    if (!isPoison) {
                        System.out.printf("Consumer %d consumed item %d  | Buffer: %s%n", id, item, buffer);
                    }
                    mutex.release(); // unlock before sleeping/branching
                    empty.release(); // we freed a slot

                    if (isPoison) {
                        System.out.printf("Consumer %d received POISON and exits%n", id);
                        break;
                    }
                    Thread.sleep(150); // simulate work
                } catch (InterruptedException ignored) {
                    break;
                }
            }
        }
    }

    // ---- Security built-ins ----
    private boolean bi_login(List<String> t) throws IOException {
        if (t.size() == 3) {
            if (auth.login(t.get(1), t.get(2))) {
                System.out.println("login ok");
            } else {
                System.out.println("login failed");
            }
            return true;
        }
        // prompt for password
        System.out.print("Username: ");
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
        String u = (t.size() >= 2) ? t.get(1) : br.readLine();
        System.out.print("Password: ");
        String p = br.readLine();
        if (auth.login(u == null ? "" : u.trim(), p == null ? "" : p)) {
            System.out.println("login ok");
        } else {
            System.out.println("login failed");
        }
        return true;
    }

    private boolean bi_logout(List<String> t) {
        auth.logout();
        System.out.println("logged out");
        return true;
    }

    private boolean bi_whoami(List<String> t) {
        if (!auth.isLoggedIn()) {
            System.out.println("not logged in");
        } else {
            var u = auth.current();
            System.out.println(u.username + " (" + u.role + ")");
        }
        return true;
    }

    // ---- Minimal grep/sort (handy for pipelines; also callable standalone) ----
    private boolean bi_grep(List<String> t) {
        if (t.size() < 2) {
            System.out.println("usage: grep <pattern>");
            return true;
        }
        String pattern = t.get(1);
        String input = lastPipelineInput != null ? lastPipelineInput : ""; // see pipeline helpers
        StringBuilder out = new StringBuilder();
        for (String line : input.split("\\R")) {
            if (line.contains(pattern))
                out.append(line).append(System.lineSeparator());
        }
        String s = out.toString();
        lastPipelineInput = null;
        System.out.print(s);
        return true;
    }

    private boolean bi_sort(List<String> t) {
        String input = lastPipelineInput != null ? lastPipelineInput : "";
        List<String> lines = new ArrayList<>(Arrays.asList(input.split("\\R")));
        lines.sort(String::compareToIgnoreCase);
        String s = String.join(System.lineSeparator(), lines);
        lastPipelineInput = null;
        System.out.println(s);
        return true;
    }

    private String lastPipelineInput = null; // buffer for built-in stages that read from pipe

    private void runPipeline(String line) throws Exception {
        // split into stages: e.g., "ls | grep txt | sort"
        String[] parts = Arrays.stream(line.split("\\|"))
                .map(String::trim).filter(s -> !s.isEmpty()).toArray(String[]::new);
        if (parts.length == 0)
            return;

        String upstream = null;
        for (int i = 0; i < parts.length; i++) {
            String stage = parts[i];
            List<String> tokens = tokenize(stage).stream()
                    .filter(tok -> !tok.equals("|"))
                    .collect(Collectors.toList());
            if (tokens.isEmpty())
                continue;
            String cmd = tokens.get(0);

            boolean isBuiltin = isPipelineBuiltin(cmd);
            if (isBuiltin) {
                // built-in stage: consume upstream text (if any)
                lastPipelineInput = upstream == null ? "" : upstream;
                String out = execBuiltinCapture(tokens);
                upstream = out; // pass to next
            } else {
                // external stage
                String out = execExternalCapture(tokens, upstream);
                upstream = out;
            }
        }

        // final output to console
        if (upstream != null && !upstream.isEmpty()) {
            System.out.print(upstream.endsWith("\n") ? upstream : upstream + System.lineSeparator());
        }
    }

    private boolean isPipelineBuiltin(String cmd) {
        // pipe-capable subset (keep this small to avoid refactoring all built-ins)
        switch (cmd) {
            case "echo":
            case "cat":
            case "ls":
            case "grep":
            case "sort":
                return true;
            default:
                return false;
        }
    }

    private String execBuiltinCapture(List<String> t) throws IOException {
        String cmd = t.get(0);
        switch (cmd) {
            case "echo":
                if (t.size() == 1)
                    return System.lineSeparator();
                String raw = String.join(" ", t.subList(1, t.size()));
                return unescape(raw) + (raw.endsWith("\\c") ? "" : System.lineSeparator());
            case "ls": {
                Path dir = cwd;
                if (t.size() > 1)
                    dir = cwd.resolve(t.get(1)).normalize();
                if (!perm.canRead(auth.current(), dir))
                    return "Permission denied\n";
                if (!Files.exists(dir))
                    return "ls: no such file or directory: " + dir + "\n";
                if (Files.isRegularFile(dir))
                    return dir.getFileName().toString() + "\n";
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
                    List<String> names = new ArrayList<>();
                    for (Path p : ds)
                        names.add(p.getFileName().toString());
                    Collections.sort(names, String.CASE_INSENSITIVE_ORDER);
                    return String.join(System.lineSeparator(), names) + System.lineSeparator();
                }
            }
            case "cat": {
                if (t.size() < 2)
                    return "usage: cat <filename>\n";
                Path f = cwd.resolve(t.get(1)).normalize();
                if (!perm.canRead(auth.current(), f))
                    return "Permission denied\n";
                if (!Files.exists(f) || !Files.isRegularFile(f))
                    return "cat: no such file: " + t.get(1) + "\n";
                return Files.readString(f, StandardCharsets.UTF_8);
            }
            case "grep": { // reads from lastPipelineInput (already set)
                String pattern = t.size() >= 2 ? t.get(1) : "";
                String input = lastPipelineInput == null ? "" : lastPipelineInput;
                StringBuilder out = new StringBuilder();
                for (String line : input.split("\\R"))
                    if (line.contains(pattern))
                        out.append(line).append("\n");
                lastPipelineInput = null;
                return out.toString();
            }
            case "sort": {
                String input = lastPipelineInput == null ? "" : lastPipelineInput;
                List<String> lines = new ArrayList<>(Arrays.asList(input.split("\\R")));
                lines.removeIf(String::isEmpty);
                lines.sort(String::compareToIgnoreCase);
                lastPipelineInput = null;
                return String.join("\n", lines) + (lines.isEmpty() ? "" : "\n");
            }
            default:
                return "unsupported builtin in pipeline: " + cmd + "\n";
        }
    }

    private String execExternalCapture(List<String> tokens, String stdin) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(tokens);
        pb.directory(cwd.toFile());
        pb.redirectErrorStream(true); // merge stderr into stdout
        Process p = pb.start();

        if (stdin != null) {
            try (OutputStream os = p.getOutputStream()) {
                os.write(stdin.getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        } else {
            p.getOutputStream().close();
        }

        String out;
        try (InputStream is = p.getInputStream()) {
            out = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        p.waitFor(60, TimeUnit.SECONDS); // avoid hanging forever
        return out;
    }

    // ==== Security: users, login, permissions ====
    static final class AuthManager {
        static final class User {
            final String username;
            final String role; // "ADMIN" or "USER"
            final String passHash; // SHA-256 base64

            User(String u, String role, String hash) {
                this.username = u;
                this.role = role;
                this.passHash = hash;
            }
        }

        private final Map<String, User> users = new HashMap<>();
        private User current = null;

        AuthManager() {
            // default users (passwords in plain here for hashing demo)
            addUser("admin", "ADMIN", "admin123");
            addUser("user", "USER", "user123");
        }

        private void addUser(String u, String role, String plain) {
            users.put(u, new User(u, role, hash(plain)));
        }

        boolean login(String u, String p) {
            User user = users.get(u);
            if (user == null)
                return false;
            if (!user.passHash.equals(hash(p)))
                return false;
            current = user;
            return true;
        }

        void logout() {
            current = null;
        }

        boolean isLoggedIn() {
            return current != null;
        }

        User current() {
            return current;
        }

        private static String hash(String s) {
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] dig = md.digest(s.getBytes(StandardCharsets.UTF_8));
                return Base64.getEncoder().encodeToString(dig);
            } catch (Exception e) {
                return "";
            }
        }
    }

    static final class PermissionManager {
        private final Path systemRoot;
        private final Map<String, String> owner = new HashMap<>(); // absolute path -> owner username

        PermissionManager(Path cwd) {
            this.systemRoot = cwd.resolve("system").normalize(); // everything under ./system is "system files"
            try {
                Files.createDirectories(systemRoot);
            } catch (IOException ignored) {
            }
        }

        // record ownership on new files/dirs
        void onCreate(AuthManager.User user, Path p, boolean isDir) {
            owner.put(p.toAbsolutePath().toString(), user.username);
        }

        boolean canRead(AuthManager.User user, Path p) {
            if (user == null)
                return false;
            // Everyone can read; tighten if you want
            return true;
        }

        boolean canWrite(AuthManager.User user, Path p) {
            if (user == null)
                return false;
            if ("ADMIN".equals(user.role))
                return true; // superuser
            // standard user cannot write under systemRoot
            Path abs = p.toAbsolutePath().normalize();
            if (abs.startsWith(systemRoot))
                return false;
            // if owner known, only owner can write
            String o = owner.get(abs.toString());
            if (o == null)
                return true; // default allow writing to untracked path outside system
            return o.equals(user.username);
        }
    }

    private static String unescape(String s) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(i + 1);
                switch (n) {
                    case 'n':
                        out.append('\n');
                        i++;
                        continue;
                    case 't':
                        out.append('\t');
                        i++;
                        continue;
                    case '\\':
                        out.append('\\');
                        i++;
                        continue;
                    default:
                        out.append(c);
                        continue; // leave unknown escapes as '\x'
                }
            }
            out.append(c);
        }
        return out.toString();
    }

}
