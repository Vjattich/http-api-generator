package benchmarks.httpbin;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;

public class LoadTest {
    public static void main(String[] args) throws Throwable {
        Path recording = null;
        if (args.length > 0 && args[0].equals("--steady-jfr")) {
            if (args.length < 2) throw new IllegalArgumentException("--steady-jfr requires a recording path");
            recording = Path.of(args[1]).toAbsolutePath();
            args = Arrays.copyOfRange(args, 2, args.length);
        }
        Path benchmark = (Files.isRegularFile(Path.of("httpbin.http"))
                ? Path.of(".") : Path.of("benchmarks", "httpbin")).toAbsolutePath().normalize();
        ensureComposeRunning(benchmark);
        Path generator = benchmark.resolve("../../BuildClientApi.java").normalize();
        Path jdk = Path.of(System.getProperty("java.home"), "bin");
        run(jdk.resolve("java").toString(), "-Dfile.encoding=UTF-8", generator.toString(),
                benchmark.resolve("httpbin.http").toString(), benchmark.toString());
        Path generated = benchmark.resolve("HttpbinApi.java");
        Path classes = Files.createTempDirectory("build-api-httpbin-");
        try {
            run(jdk.resolve("javac").toString(), "-encoding", "UTF-8", "-classpath", classes.toString(),
                    "-d", classes.toString(), generated.toString(),
                    benchmark.resolve("HttpbinLoad.java").toString());

            // Run under the caller's JFR settings with only the freshly compiled benchmark classes.
            try (var loader = new URLClassLoader(new URL[] {classes.toUri().toURL()},
                    ClassLoader.getPlatformClassLoader())) {
                var workload = loader.loadClass("HttpbinLoad");
                workload.getMethod("run", String[].class, Path.class).invoke(null, args, recording);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        } finally {
            try (var paths = Files.walk(classes)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static void ensureComposeRunning(Path benchmark) throws IOException, InterruptedException {
        String composeFile = benchmark.resolve("compose.yaml").toString();
        Process compose;
        try {
            compose = new ProcessBuilder("docker", "compose", "-f", composeFile,
                    "ps", "--status", "running", "--quiet", "httpbin")
                    .directory(benchmark.toFile())
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .start();
        } catch (IOException e) {
            throw new IOException("Could not launch Docker Compose. Make sure docker is available on PATH.", e);
        }
        try (var output = compose.getInputStream()) {
            if (!compose.waitFor(10, TimeUnit.SECONDS)) {
                throw new IOException("Docker Compose status check timed out. Check that Docker is running.");
            }
            if (compose.exitValue() != 0) {
                throw new IOException("Docker Compose status check failed. Check that Docker is running.");
            }
            if (output.read() != -1) return;
        } finally {
            if (compose.isAlive()) compose.destroyForcibly();
        }

        System.out.println("Starting the httpbin Compose service...");
        run(new ProcessBuilder("docker", "compose", "-f", composeFile, "up", "-d", "httpbin")
                .directory(benchmark.toFile()));
    }

    private static void run(String... command) throws IOException, InterruptedException {
        run(new ProcessBuilder(command));
    }

    private static void run(ProcessBuilder process) throws IOException, InterruptedException {
        int exit = process.inheritIO().start().waitFor();
        if (exit != 0) {
            throw new IOException(Path.of(process.command().getFirst()).getFileName() + " exited with code " + exit);
        }
    }
}
