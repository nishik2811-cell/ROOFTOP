package rooftop.direct;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Runs a system command. An interface so the tests can play back what nmcli or PowerShell would print. */
public interface Sys {
    /** Exit code (-1 if it could not run or timed out) and everything it printed. */
    record Result(int code, String out) {
        public boolean ok() {
            return code == 0;
        }
    }

    Result run(List<String> command, String stdin, int timeoutSeconds);

    default Result run(List<String> command) {
        return run(command, null, 20);
    }

    /** The real thing: English output (so it can be read), a time limit, and never an exception. */
    Sys REAL = (command, stdin, timeoutSeconds) -> {
        try {
            ProcessBuilder pb = new ProcessBuilder(command).redirectErrorStream(true);
            pb.environment().put("LC_ALL", "C");
            Process p = pb.start();
            try (OutputStream in = p.getOutputStream()) {
                if (stdin != null) in.write(stdin.getBytes(StandardCharsets.UTF_8));
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try (InputStream s = p.getInputStream()) { s.transferTo(out); } catch (IOException ignored) { }
            }, "rooftop-sys");
            reader.setDaemon(true);
            reader.start();
            if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return new Result(-1, "timed out");
            }
            reader.join(2000);
            synchronized (out) {
                return new Result(p.exitValue(), out.toString(StandardCharsets.UTF_8).strip());
            }
        } catch (IOException e) {
            return new Result(-1, "not found: " + command.get(0));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(-1, "interrupted");
        }
    };
}
