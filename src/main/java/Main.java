import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public class Main {

    static String cwd = System.getProperty("user.dir");
    static final Set<String> BUILTINS = Set.of("exit", "echo", "type", "pwd", "cd", "jobs");

    public static void main(String[] args) throws Exception {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));

        while (true) {
            System.out.print("$ ");
            System.out.flush();

            String line = reader.readLine();
            if (line == null) {
                break; // EOF (Ctrl+D)
            }
            line = line.trim();
            if (line.isEmpty()) {
                continue;
            }

            try {
                List<String> rawTokens = tokenize(line);
                if (rawTokens.isEmpty()) continue;

                List<String> cmdTokens = new ArrayList<>();
                File outFile = null, errFile = null;
                boolean outAppend = false, errAppend = false;

                for (int i = 0; i < rawTokens.size(); i++) {
                    String t = rawTokens.get(i);
                    if (t.equals("1>") || t.equals(">")) {
                        outFile = resolvePath(rawTokens.get(++i));
                        outAppend = false;
                    } else if (t.equals("1>>") || t.equals(">>")) {
                        outFile = resolvePath(rawTokens.get(++i));
                        outAppend = true;
                    } else if (t.equals("2>")) {
                        errFile = resolvePath(rawTokens.get(++i));
                        errAppend = false;
                    } else if (t.equals("2>>")) {
                        errFile = resolvePath(rawTokens.get(++i));
                        errAppend = true;
                    } else {
                        cmdTokens.add(t);
                    }
                }

                if (cmdTokens.isEmpty()) continue;
                runCommand(cmdTokens, outFile, outAppend, errFile, errAppend);

            } catch (Exception e) {
                System.err.println("error: " + e.getMessage());
            }
        }
    }

    // ---------- Tokenizer: handles quotes, backslash escaping, redirection operators ----------
    static List<String> tokenize(String line) {
        List<String> tokens = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inSingle = false, inDouble = false, tokenStarted = false;
        int i = 0, n = line.length();

        while (i < n) {
            char c = line.charAt(i);

            if (inSingle) {
                if (c == '\'') {
                    inSingle = false;
                    i++;
                } else {
                    cur.append(c);
                    i++;
                }
                continue;
            }

            if (inDouble) {
                if (c == '"') {
                    inDouble = false;
                    i++;
                } else if (c == '\\' && i + 1 < n && isDoubleEscapable(line.charAt(i + 1))) {
                    cur.append(line.charAt(i + 1));
                    i += 2;
                } else {
                    cur.append(c);
                    i++;
                }
                continue;
            }

            if (c == '\'') {
                inSingle = true;
                tokenStarted = true;
                i++;
                continue;
            }
            if (c == '"') {
                inDouble = true;
                tokenStarted = true;
                i++;
                continue;
            }
            if (c == '\\' && i + 1 < n) {
                cur.append(line.charAt(i + 1));
                tokenStarted = true;
                i += 2;
                continue;
            }
            if (Character.isWhitespace(c)) {
                if (tokenStarted || cur.length() > 0) {
                    tokens.add(cur.toString());
                    cur.setLength(0);
                    tokenStarted = false;
                }
                i++;
                continue;
            }
            if (c == '>') {
                String fd = "1";
                String curStr = cur.toString();
                if (curStr.equals("1") || curStr.equals("2")) {
                    fd = curStr;
                    cur.setLength(0);
                } else if (cur.length() > 0) {
                    tokens.add(cur.toString());
                    cur.setLength(0);
                }
                i++;
                boolean append = false;
                if (i < n && line.charAt(i) == '>') {
                    append = true;
                    i++;
                }
                tokens.add(fd + (append ? ">>" : ">"));
                tokenStarted = false;
                continue;
            }

            cur.append(c);
            tokenStarted = true;
            i++;
        }

        if (tokenStarted || cur.length() > 0) {
            tokens.add(cur.toString());
        }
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
            if (f.isFile() && f.canExecute()) {
                return f.getPath();
            }
        }
        return null;
    }

    // ---------- Command execution ----------
    static void runCommand(List<String> cmdTokens, File outFile, boolean outAppend,
                            File errFile, boolean errAppend) throws Exception {
        String cmd = cmdTokens.get(0);
        List<String> cmdArgs = cmdTokens.subList(1, cmdTokens.size());

        if (BUILTINS.contains(cmd)) {
            PrintStream outStream = System.out;
            PrintStream errStream = System.err;
            FileOutputStream outFos = null, errFos = null;
            try {
                if (outFile != null) {
                    outFos = new FileOutputStream(outFile, outAppend);
                    outStream = new PrintStream(outFos);
                }
                if (errFile != null) {
                    errFos = new FileOutputStream(errFile, errAppend);
                    errStream = new PrintStream(errFos);
                }
                runBuiltin(cmd, cmdArgs, outStream, errStream);
            } finally {
                if (outFos != null) { outStream.flush(); outStream.close(); }
                if (errFos != null) { errStream.flush(); errStream.close(); }
            }
            return;
        }

        // External command
        List<String> full = new ArrayList<>();
        full.add(cmd);
        full.addAll(cmdArgs);

        try {
            ProcessBuilder pb = new ProcessBuilder(full);
            pb.directory(new File(cwd));

            pb.redirectInput(ProcessBuilder.Redirect.INHERIT);
            if (outFile != null) {
                pb.redirectOutput(outAppend ? ProcessBuilder.Redirect.appendTo(outFile)
                                             : ProcessBuilder.Redirect.to(outFile));
            } else {
                pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
            }
            if (errFile != null) {
                pb.redirectError(errAppend ? ProcessBuilder.Redirect.appendTo(errFile)
                                            : ProcessBuilder.Redirect.to(errFile));
            } else {
                pb.redirectError(ProcessBuilder.Redirect.INHERIT);
            }

            Process p = pb.start();
            p.waitFor();
        } catch (IOException e) {
            System.err.println(cmd + ": command not found");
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
                if (target.equals("~")) {
                    target = System.getenv("HOME");
                } else if (target.startsWith("~/")) {
                    target = System.getenv("HOME") + target.substring(1);
                }
                File f = new File(target);
                if (!f.isAbsolute()) {
                    f = new File(cwd, target);
                }
                try {
                    f = f.getCanonicalFile();
                } catch (IOException ignored) {}

                if (f.isDirectory()) {
                    cwd = f.getPath();
                } else {
                    err.println("cd: " + target + ": No such file or directory");
                }
                return;
            }
            case "type": {
                if (args.isEmpty()) return;
                String name = args.get(0);
                if (BUILTINS.contains(name)) {
                    out.println(name + " is a shell builtin");
                } else {
                    String path = findInPath(name);
                    if (path != null) {
                        out.println(name + " is " + path);
                    } else {
                        out.println(name + ": not found");
                    }
                }
                return;
            }
            case "jobs": {
                // Filled in once we add Background Jobs (part 2)
                return;
            }
        }
    }
}