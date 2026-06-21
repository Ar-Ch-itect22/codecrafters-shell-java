import java.io.ByteArrayOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

public class Main {

    static String cwd = System.getProperty("user.dir");
    static final Set<String> BUILTINS = Set.of("exit", "echo", "type", "pwd", "cd", "jobs");
    static List<Job> jobs = new ArrayList<>();
    static long startSeqCounter = 0;

    static class Job {
        int id;
        Process process;
        String cmdLine; // base command text, WITHOUT trailing "&"
        long startSeq;  // chronological start order, used for +/- markers (never recycled)
    }

    // Pads a status word ("Running", "Done") to a fixed column width so the
    // command text always starts at the same column, matching CodeCrafters' format.
    static String padStatus(String status) {
        int targetWidth = 24; // "Running" (7 chars) + 17 spaces, as required by the stage spec
        StringBuilder sb = new StringBuilder(status);
        while (sb.length() < targetWidth) sb.append(' ');
        return sb.toString();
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
        int id = 1;
        outer:
        while (true) {
            for (Job j : jobs) {
                if (j.id == id) { id++; continue outer; }
            }
            return id;
        }
    }

    static void reapJobs() {
        Iterator<Job> it = jobs.iterator();
        while (it.hasNext()) {
            Job j = it.next();
            if (!j.process.isAlive()) {
                System.out.println("[" + j.id + "]+  " + padStatus("Done") + j.cmdLine);
                it.remove();
            }
        }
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
                job.startSeq = ++startSeqCounter;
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

    // ---------- Pipelines (sequential buffering; supports builtins mixed with external commands) ----------
    static void runPipeline(List<Stage> stages, boolean background, String displayLine) throws Exception {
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
            job.startSeq = ++startSeqCounter;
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
                List<Job> byRecency = new ArrayList<>(jobs);
                byRecency.sort((a, b) -> Long.compare(b.startSeq, a.startSeq)); // most recent first
                Job current = byRecency.size() >= 1 ? byRecency.get(0) : null;
                Job previous = byRecency.size() >= 2 ? byRecency.get(1) : null;

                List<Job> byId = new ArrayList<>(jobs);
                byId.sort((a, b) -> Integer.compare(a.id, b.id));

                for (Job j : byId) {
                    String marker = " ";
                    if (j == current) marker = "+";
                    else if (j == previous) marker = "-";
                    out.println("[" + j.id + "]" + marker + "  " + padStatus("Running") + j.cmdLine + " &");
                }
                return;
            }
        }
    }
}