import java.io.ByteArrayOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public class Main {

    static String cwd = System.getProperty("user.dir");
    static final Set<String> BUILTINS = Set.of("exit", "echo", "type", "pwd", "cd", "jobs");
    static List<Job> jobs = new ArrayList<>();

    static class Job {
        int id;
        Process process;
        String cmdLine; // base command text, WITHOUT trailing "&"
    }

    // CodeCrafters' format uses a fixed 17-space gap after the status word
    // (NOT a fixed total column width — "Running" and "Done" both get exactly 17 spaces after them).
    static String padStatus(String status) {
        return status + "                 "; // 17 spaces
    }

    static class Stage {
        List<String> cmdTokens = new ArrayList<>();
        File outFile = null, errFile = null;
        boolean outAppend = false, errAppend = false;
    }

    public static void main(String[] args) throws Exception {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));

        while (true) {
            reapJobs(); // reap finished background jobs before showing the next prompt

            System.out.print("$ ");
            System.out.flush();

            String line = reader.readLine();
            if (line == null) break; // EOF (Ctrl+D)

            String trimmedLine = line.trim();
            if (trimmedLine.isEmpty()) continue;

            try {
                List<String> rawTokens = tokenize(trimmedLine);
                if (rawTokens.isEmpty()) continue;

                boolean background = false;
                if (rawTokens.get(rawTokens.size() - 1).equals("&")) {
                    background = true;
                    rawTokens.remove(rawTokens.size() - 1);
                }
                if (rawTokens.isEmpty()) continue;

                // split into pipeline segments on "|"
                List<List<String>> rawSegments = new ArrayList<>();
                List<String> currentSeg = new ArrayList<>();
                for (String t : rawTokens) {
                    if (t.equals("|")) {
                        rawSegments.add(currentSeg);
                        currentSeg = new ArrayList<>();
                    } else {
                        currentSeg.add(t);
                    }
                }
                rawSegments.add(currentSeg);

                List<Stage> stages = new ArrayList<>();
                for (List<String> segTokens : rawSegments) {
                    Stage st = new Stage();
                    for (int i = 0; i < segTokens.size(); i++) {
                        String t = segTokens.get(i);
                        if (t.equals("1>") || t.equals(">")) {
                            st.outFile = resolvePath(segTokens.get(++i));
                            st.outAppend = false;
                        } else if (t.equals("1>>") || t.equals(">>")) {
                            st.outFile = resolvePath(segTokens.get(++i));
                            st.outAppend = true;
                        } else if (t.equals("2>")) {
                            st.errFile = resolvePath(segTokens.get(++i));
                            st.errAppend = false;
                        } else if (t.equals("2>>")) {
                            st.errFile = resolvePath(segTokens.get(++i));
                            st.errAppend = true;
                        } else {
                            st.cmdTokens.add(t);
                        }
                    }
                    stages.add(st);
                }
                stages.removeIf(s -> s.cmdTokens.isEmpty());
                if (stages.isEmpty()) continue;

                if (stages.size() == 1) {
                    Stage s = stages.get(0);
                    runCommand(s.cmdTokens, s.outFile, s.outAppend, s.errFile, s.errAppend, background, trimmedLine);
                } else {
                    runPipeline(stages, background, trimmedLine);
                }

            } catch (Exception e) {
                System.err.println("error: " + e.getMessage());
            }
        }
    }

    // ---------- Background job bookkeeping ----------
    static int nextJobId() {
        if (jobs.isEmpty()) return 1;
        int max = 0;
        for (Job j : jobs) max = Math.max(max, j.id);
        return max + 1;
    }

    // Shared by automatic pre-prompt reaping and the `jobs` builtin.
    // Markers are computed from the FULL current snapshot (including jobs about to be
    // removed as Done) before anything is removed, then Done jobs are stripped from the table.
    static void reapAndDisplay(PrintStream out, boolean includeRunning) {
        if (jobs.isEmpty()) return;

        List<Job> byIdDesc = new ArrayList<>(jobs);
        byIdDesc.sort((a, b) -> Integer.compare(b.id, a.id));
        Job current = byIdDesc.size() >= 1 ? byIdDesc.get(0) : null;
        Job previous = byIdDesc.size() >= 2 ? byIdDesc.get(1) : null;

        List<Job> byIdAsc = new ArrayList<>(jobs);
        byIdAsc.sort((a, b) -> Integer.compare(a.id, b.id));

        List<Job> toRemove = new ArrayList<>();
        for (Job j : byIdAsc) {
            String marker = (j == current) ? "+" : (j == previous) ? "-" : " ";
            boolean exited;
            try {
                exited = j.process.waitFor(15, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                exited = !j.process.isAlive();
            }
            if (exited) {
                out.println("[" + j.id + "]" + marker + "  " + padStatus("Done") + j.cmdLine);
                toRemove.add(j);
            } else if (includeRunning) {
                out.println("[" + j.id + "]" + marker + "  " + padStatus("Running") + j.cmdLine + " &");
            }
        }
        jobs.removeAll(toRemove);
    }

    static void reapJobs() {
        reapAndDisplay(System.out, false);
    }

    // ---------- Tokenizer: quotes, backslash escaping, redirection, pipe, background ----------
    static List<String> tokenize(String line) {
        List<String> tokens = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inSingle = false, inDouble = false, tokenStarted = false;
        int i = 0, n = line.length();

        while (i < n) {
            char c = line.charAt(i);

            if (inSingle) {
                if (c == '\'') { inSingle = false; i++; }
                else { cur.append(c); i++; }
                continue;
            }
            if (inDouble) {
                if (c == '"') { inDouble = false; i++; }
                else if (c == '\\' && i + 1 < n && isDoubleEscapable(line.charAt(i + 1))) {
                    cur.append(line.charAt(i + 1)); i += 2;
                } else { cur.append(c); i++; }
                continue;
            }

            if (c == '\'') { inSingle = true; tokenStarted = true; i++; continue; }
            if (c == '"') { inDouble = true; tokenStarted = true; i++; continue; }
            if (c == '\\' && i + 1 < n) {
                cur.append(line.charAt(i + 1)); tokenStarted = true; i += 2; continue;
            }
            if (Character.isWhitespace(c)) {
                if (tokenStarted || cur.length() > 0) {
                    tokens.add(cur.toString()); cur.setLength(0); tokenStarted = false;
                }
                i++; continue;
            }
            if (c == '|') {
                if (cur.length() > 0) { tokens.add(cur.toString()); cur.setLength(0); }
                tokens.add("|"); tokenStarted = false; i++; continue;
            }
            if (c == '&') {
                if (cur.length() > 0) { tokens.add(cur.toString()); cur.setLength(0); }
                tokens.add("&"); tokenStarted = false; i++; continue;
            }
            if (c == '>') {
                String fd = "1";
                String curStr = cur.toString();
                if (curStr.equals("1") || curStr.equals("2")) { fd = curStr; cur.setLength(0); }
                else if (cur.length() > 0) { tokens.add(cur.toString()); cur.setLength(0); }
                i++;
                boolean append = false;
                if (i < n && line.charAt(i) == '>') { append = true; i++; }
                tokens.add(fd + (append ? ">>" : ">"));
                tokenStarted = false;
                continue;
            }

            cur.append(c); tokenStarted = true; i++;
        }

        if (tokenStarted || cur.length() > 0) tokens.add(cur.toString());
        return tokens;
    }

    static boolean isDoubleEscapable(char c) {
        return c == '\\' || c == '$' || c == '"' || c == '\n' || c == '`';
    }

    // ---------- Path resolution ----------
    static File resolvePath(String p) {
        File f = new File(p);
        if (f.isAbsolute()) return f;
        return new File(cwd, p);
    }

    static String findInPath(String name) {
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null) return null;
        for (String dir : pathEnv.split(File.pathSeparator)) {
            File f = new File(dir, name);
            if (f.isFile() && f.canExecute()) return f.getPath();
        }
        return null;
    }

    // ---------- Single command (builtin or external, possibly backgrounded) ----------
    static void runCommand(List<String> cmdTokens, File outFile, boolean outAppend,
                            File errFile, boolean errAppend, boolean background, String displayLine) throws Exception {
        String cmd = cmdTokens.get(0);
        List<String> cmdArgs = cmdTokens.subList(1, cmdTokens.size());

        if (BUILTINS.contains(cmd)) {
            PrintStream outStream = System.out;
            PrintStream errStream = System.err;
            FileOutputStream outFos = null, errFos = null;
            try {
                if (outFile != null) { outFos = new FileOutputStream(outFile, outAppend); outStream = new PrintStream(outFos); }
                if (errFile != null) { errFos = new FileOutputStream(errFile, errAppend); errStream = new PrintStream(errFos); }
                runBuiltin(cmd, cmdArgs, outStream, errStream);
            } finally {
                if (outFos != null) { outStream.flush(); outStream.close(); }
                if (errFos != null) { errStream.flush(); errStream.close(); }
            }
            return;
        }

        List<String> full = new ArrayList<>();
        full.add(cmd);
        full.addAll(cmdArgs);

        try {
            ProcessBuilder pb = new ProcessBuilder(full);
            pb.directory(new File(cwd));
            pb.redirectInput(ProcessBuilder.Redirect.INHERIT);
            pb.redirectOutput(outFile != null
                    ? (outAppend ? ProcessBuilder.Redirect.appendTo(outFile) : ProcessBuilder.Redirect.to(outFile))
                    : ProcessBuilder.Redirect.INHERIT);
            pb.redirectError(errFile != null
                    ? (errAppend ? ProcessBuilder.Redirect.appendTo(errFile) : ProcessBuilder.Redirect.to(errFile))
                    : ProcessBuilder.Redirect.INHERIT);

            Process p = pb.start();

            if (background) {
                int id = nextJobId();
                Job job = new Job();
                job.id = id;
                job.process = p;
                job.cmdLine = displayLine.endsWith("&") ? displayLine.substring(0, displayLine.length() - 1).trim() : displayLine;
                jobs.add(job);
                System.out.println("[" + id + "] " + p.pid());
            } else {
                p.waitFor();
            }
        } catch (IOException e) {
            System.err.println(cmd + ": command not found");
        }
    }

    // ---------- Pipelines ----------
    static void runPipeline(List<Stage> stages, boolean background, String displayLine) throws Exception {
        boolean allExternal = stages.stream().noneMatch(s -> BUILTINS.contains(s.cmdTokens.get(0)));

        if (allExternal) {
            runPipelineTruePipe(stages, background, displayLine);
        } else {
            runPipelineBuffered(stages, background, displayLine);
        }
    }

    // True OS-level pipe via ProcessBuilder.startPipeline — real streaming, no buffering by us.
    // This is required for commands like `tail -f` that never close stdout on their own.
    static void runPipelineTruePipe(List<Stage> stages, boolean background, String displayLine) throws Exception {
        List<ProcessBuilder> pbs = new ArrayList<>();

        for (int idx = 0; idx < stages.size(); idx++) {
            boolean isLast = idx == stages.size() - 1;
            Stage s = stages.get(idx);
            List<String> full = new ArrayList<>(s.cmdTokens);

            ProcessBuilder pb = new ProcessBuilder(full);
            pb.directory(new File(cwd));

            if (idx == 0) {
                pb.redirectInput(ProcessBuilder.Redirect.INHERIT);
            }
            // intermediate stdin is wired automatically by startPipeline; don't touch it here.

            if (isLast) {
                pb.redirectOutput(s.outFile != null
                        ? (s.outAppend ? ProcessBuilder.Redirect.appendTo(s.outFile) : ProcessBuilder.Redirect.to(s.outFile))
                        : ProcessBuilder.Redirect.INHERIT);
            }
            // intermediate stdout is wired automatically by startPipeline; don't touch it here.

            pb.redirectError(s.errFile != null
                    ? (s.errAppend ? ProcessBuilder.Redirect.appendTo(s.errFile) : ProcessBuilder.Redirect.to(s.errFile))
                    : ProcessBuilder.Redirect.INHERIT);

            pbs.add(pb);
        }

        List<Process> procs = ProcessBuilder.startPipeline(pbs);
        Process last = procs.get(procs.size() - 1);

        if (background) {
            int id = nextJobId();
            Job job = new Job();
            job.id = id;
            job.process = last;
            job.cmdLine = displayLine.endsWith("&") ? displayLine.substring(0, displayLine.length() - 1).trim() : displayLine;
            jobs.add(job);
            System.out.println("[" + id + "] " + last.pid());
        } else {
            for (Process p : procs) p.waitFor();
        }
    }

    // Sequential buffering fallback — used only when a builtin is mixed into the pipeline,
    // since none of our builtins stream output, buffering them is safe and much simpler.
    static void runPipelineBuffered(List<Stage> stages, boolean background, String displayLine) throws Exception {
        byte[] inputForNext = null;
        Process lastProcess = null;

        for (int idx = 0; idx < stages.size(); idx++) {
            boolean isLast = idx == stages.size() - 1;
            Stage s = stages.get(idx);
            String cmd = s.cmdTokens.get(0);
            List<String> cmdArgs = s.cmdTokens.subList(1, s.cmdTokens.size());

            if (BUILTINS.contains(cmd)) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                PrintStream capture = new PrintStream(baos);
                PrintStream errStream = System.err;
                FileOutputStream errFos = null;
                if (isLast && s.errFile != null) {
                    errFos = new FileOutputStream(s.errFile, s.errAppend);
                    errStream = new PrintStream(errFos);
                }
                runBuiltin(cmd, cmdArgs, capture, errStream);
                capture.flush();
                if (errFos != null) { errStream.flush(); errStream.close(); }

                if (isLast) {
                    OutputStream realOut = s.outFile != null
                            ? new FileOutputStream(s.outFile, s.outAppend)
                            : System.out;
                    realOut.write(baos.toByteArray());
                    realOut.flush();
                    if (s.outFile != null) realOut.close();
                } else {
                    inputForNext = baos.toByteArray();
                }
            } else {
                List<String> full = new ArrayList<>();
                full.add(cmd);
                full.addAll(cmdArgs);

                ProcessBuilder pb = new ProcessBuilder(full);
                pb.directory(new File(cwd));

                if (idx == 0) {
                    pb.redirectInput(ProcessBuilder.Redirect.INHERIT);
                } else {
                    pb.redirectInput(ProcessBuilder.Redirect.PIPE);
                }

                if (isLast) {
                    pb.redirectOutput(s.outFile != null
                            ? (s.outAppend ? ProcessBuilder.Redirect.appendTo(s.outFile) : ProcessBuilder.Redirect.to(s.outFile))
                            : ProcessBuilder.Redirect.INHERIT);
                } else {
                    pb.redirectOutput(ProcessBuilder.Redirect.PIPE);
                }

                pb.redirectError(s.errFile != null
                        ? (s.errAppend ? ProcessBuilder.Redirect.appendTo(s.errFile) : ProcessBuilder.Redirect.to(s.errFile))
                        : ProcessBuilder.Redirect.INHERIT);

                Process p = pb.start();

                if (idx > 0) {
                    if (inputForNext != null) p.getOutputStream().write(inputForNext);
                    p.getOutputStream().close();
                }

                if (!isLast) {
                    inputForNext = p.getInputStream().readAllBytes();
                    p.waitFor();
                } else {
                    lastProcess = p;
                    if (!background) {
                        p.waitFor();
                    }
                }
            }
        }

        if (background && lastProcess != null) {
            int id = nextJobId();
            Job job = new Job();
            job.id = id;
            job.process = lastProcess;
            job.cmdLine = displayLine.endsWith("&") ? displayLine.substring(0, displayLine.length() - 1).trim() : displayLine;
            jobs.add(job);
            System.out.println("[" + id + "] " + lastProcess.pid());
        }
    }

    static void runBuiltin(String cmd, List<String> args, PrintStream out, PrintStream err) {
        switch (cmd) {
            case "exit": {
                int code = 0;
                if (!args.isEmpty()) {
                    try { code = Integer.parseInt(args.get(0)); } catch (NumberFormatException ignored) {}
                }
                System.exit(code);
                return;
            }
            case "echo": {
                out.println(String.join(" ", args));
                return;
            }
            case "pwd": {
                out.println(cwd);
                return;
            }
            case "cd": {
                String target = args.isEmpty() ? System.getenv("HOME") : args.get(0);
                if (target.equals("~")) target = System.getenv("HOME");
                else if (target.startsWith("~/")) target = System.getenv("HOME") + target.substring(1);
                File f = new File(target);
                if (!f.isAbsolute()) f = new File(cwd, target);
                try { f = f.getCanonicalFile(); } catch (IOException ignored) {}
                if (f.isDirectory()) cwd = f.getPath();
                else err.println("cd: " + target + ": No such file or directory");
                return;
            }
            case "type": {
                if (args.isEmpty()) return;
                String name = args.get(0);
                if (BUILTINS.contains(name)) out.println(name + " is a shell builtin");
                else {
                    String path = findInPath(name);
                    out.println(path != null ? (name + " is " + path) : (name + ": not found"));
                }
                return;
            }
            case "jobs": {
                reapAndDisplay(out, true);
                return;
            }
        }
    }
}