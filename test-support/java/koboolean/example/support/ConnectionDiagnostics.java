package koboolean.example.support;

import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestExecutionExceptionHandler;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Adds to a test that could not reach its own server what is needed to tell why: which process listens on the port, on which address,
 * whether the context and its server still run, and what ran before. Nothing of the request is recorded.
 * The last time this happened (six {@code ConnectException}s after about 15.6 s each) only the exceptions were left; that is what macOS
 * answers when another process listens on 127.0.0.1 with the same port and does not accept.
 */
public final class ConnectionDiagnostics implements BeforeAllCallback, TestExecutionExceptionHandler {

    private static final List<String> CLASSES = new CopyOnWriteArrayList<>();

    @Override
    public void beforeAll(ExtensionContext context) {
        CLASSES.add(Instant.now() + " " + context.getRequiredTestClass().getSimpleName());
    }

    @Override
    public void handleTestExecutionException(ExtensionContext context, Throwable failure) throws Throwable {
        if (failure instanceof IOException) {
            try {
                failure.addSuppressed(new AssertionError(report(SpringExtension.getApplicationContext(context))));
            } catch (Exception e) {
                failure.addSuppressed(e);
            }
        }
        throw failure;
    }

    static String report(ApplicationContext context) throws Exception {
        WebServerApplicationContext server = (WebServerApplicationContext) context;
        int port = server.getWebServer().getPort();
        return "now=" + Instant.now()
                + "\nserver port=" + port + " address=" + context.getEnvironment().getProperty("server.address")
                + " local.server.port=" + context.getEnvironment().getProperty("local.server.port")
                + "\ncontext started=" + Instant.ofEpochMilli(context.getStartupDate()) + " running=" + ((ConfigurableApplicationContext) context).isRunning()
                + " active=" + ((ConfigurableApplicationContext) context).isActive()
                + "\nconnect again: " + connect(port)
                + "\nlisteners:\n" + run("lsof", "-nP", "-iTCP:" + port)
                + "test classes so far: " + CLASSES
                + "\nserver threads: " + Thread.getAllStackTraces().entrySet().stream()
                .filter(thread -> thread.getKey().getName().matches(".*(http|nio|kqueue|epoll|webserver).*"))
                .map(thread -> thread.getKey().getName() + "=" + thread.getKey().getState() + (thread.getValue().length > 0 ? "@" + thread.getValue()[0] : ""))
                .collect(Collectors.joining(", "));
    }

    private static String connect(int port) {
        long started = System.nanoTime();
        String result;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 3_000);
            result = "connected from " + socket.getLocalPort();
        } catch (IOException e) {
            result = e.toString();
        }
        return result + " after " + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) + "ms";
    }

    private static String run(String... command) throws InterruptedException {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            process.getOutputStream().close();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return command[0] + " timed out\n";
            }
            return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return command[0] + " is not available\n";
        }
    }
}
