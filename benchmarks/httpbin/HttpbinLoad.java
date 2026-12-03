import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import jdk.jfr.Configuration;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.StackTrace;
import jdk.jfr.Threshold;

public class HttpbinLoad {
    private static final int LATENCY_BUCKETS = 100_001; // 100 us buckets up to 10 s
    private static final long BUCKET_NANOS = 100_000L;
    private static final String SEARCH = "café + tea & coffee";
    private static final String EVENT = "page_view";
    private static final String MESSAGE = "Opened \"catalog\"\nfrom search";
    private static final HttpbinApi.SearchRequest[] SEARCH_REQUESTS = buildSearchRequests();
    private static final HttpbinApi.SubmitEventRequest SUBMIT_EVENT_REQUEST =
            new HttpbinApi.SubmitEventRequest(EVENT, MESSAGE);
    private static final HttpbinApi.ReadWithDelayRequest DELAY_REQUEST = new HttpbinApi.ReadWithDelayRequest();

    private static HttpbinApi.SearchRequest[] buildSearchRequests() {
        var requests = new HttpbinApi.SearchRequest[20];
        for (int i = 0; i < requests.length; i++) {
            requests[i] = new HttpbinApi.SearchRequest(SEARCH, Integer.toString(i + 1));
        }
        return requests;
    }

    private enum Route { SEARCH, SUBMIT_EVENT, READ_WITH_DELAY }

    public static void run(String[] args, Path recordingPath) throws Exception {
        boolean includeDelay = true;
        var positional = new ArrayList<String>(args.length);
        for (String arg : args) {
            if ("--no-delay".equals(arg)) {
                includeDelay = false;
            } else {
                positional.add(arg);
            }
        }
        if (positional.size() > 3) {
            throw new IllegalArgumentException(
                    "Usage: java LoadTest.java [--steady-jfr file] [--no-delay] [seconds] [workers] [warmupSeconds]");
        }
        int seconds = readInt("seconds", !positional.isEmpty() ? positional.get(0) : "30", 1, 3600);
        int workers = readInt("workers", positional.size() > 1 ? positional.get(1) : "8", 1, 32);
        int warmup = readInt("warmupSeconds", positional.size() > 2 ? positional.get(2) : "3", 0, 60);
        int port = readInt("HTTPBIN_PORT", System.getenv().getOrDefault("HTTPBIN_PORT", "18080"), 1, 65535);
        String baseUrl = "http://127.0.0.1:" + port;
        try (var client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(2))
                .build()) {
            awaitReady(client, baseUrl);
            var api = new HttpbinApi(client, Map.of("baseUrl", baseUrl));
            System.out.printf("go-httpbin at %s, %d workers, %ds warmup, %ds measured%s%n",
                    baseUrl, workers, warmup, seconds, includeDelay ? "" : " (no-delay)");
            if (warmup > 0) runPhase(api, workers, warmup, includeDelay, false);
            if (recordingPath == null) {
                runPhase(api, workers, seconds, includeDelay, true);
            } else {
                try (var recording = new Recording(Configuration.getConfiguration("profile"))) {
                    recording.setDestination(recordingPath);
                    recording.start();
                    try {
                        runPhase(api, workers, seconds, includeDelay, true);
                    } finally {
                        recording.stop();
                    }
                }
                System.out.println("Recording saved to " + recordingPath);
            }
        }
    }

    private static int readInt(String label, String value, int min, int max) {
        int result = Integer.parseInt(value);
        if (result < min || result > max) {
            throw new IllegalArgumentException(label + " must be between " + min + " and " + max);
        }
        return result;
    }

    private static void awaitReady(HttpClient client, String baseUrl) throws InterruptedException, IOException {
        var request = HttpRequest.newBuilder(URI.create(baseUrl + "/status/200"))
                .timeout(Duration.ofSeconds(1)).build();
        IOException lastFailure = null;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        do {
            try {
                int status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
                if (status == 200) return;
                lastFailure = new IOException("Readiness probe returned HTTP " + status);
            } catch (IOException failure) {
                lastFailure = failure;
            }
            Thread.sleep(200);
        } while (System.nanoTime() < deadline);
        throw new IOException("go-httpbin is unavailable at " + baseUrl + ". Run docker compose up -d httpbin.",
                lastFailure);
    }

    private static void runPhase(HttpbinApi api, int workers, int seconds, boolean includeDelay, boolean measure) throws Exception {
        var totals = new long[Route.values().length][LATENCY_BUCKETS];
        var tasks = new ArrayList<Future<long[][]>>(workers);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            long start = System.nanoTime();
            long deadline = start + TimeUnit.SECONDS.toNanos(seconds);
            for (int worker = 0; worker < workers; worker++) {
                int offset = worker;
                tasks.add(executor.submit(() -> drive(api, deadline, offset, includeDelay, measure)));
            }
            try {
                for (var task : tasks) {
                    long remaining = deadline - System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    var samples = task.get(remaining, TimeUnit.NANOSECONDS);
                    if (measure) {
                        for (int route = 0; route < totals.length; route++) {
                            for (int i = 0; i < LATENCY_BUCKETS; i++) totals[route][i] += samples[route][i];
                        }
                    }
                }
            } finally {
                tasks.forEach(task -> task.cancel(true));
            }
            if (measure) report(totals, includeDelay, (System.nanoTime() - start) / 1e9);
        }
    }

    private static long[][] drive(HttpbinApi api, long deadline, int sequence, boolean includeDelay, boolean measure)
            throws IOException, InterruptedException {
        var samples = measure ? new long[Route.values().length][LATENCY_BUCKETS] : null;
        while (System.nanoTime() < deadline) {
            int seq = sequence++ & Integer.MAX_VALUE;
            Route route;
            if (includeDelay) {
                int slot = seq % 10;
                route = slot < 6 ? Route.SEARCH : slot < 9 ? Route.SUBMIT_EVENT : Route.READ_WITH_DELAY;
            } else {
                int slot = seq % 9;
                route = slot < 6 ? Route.SEARCH : Route.SUBMIT_EVENT;
            }
            if (!measure) {
                call(api, route, seq);
                continue;
            }
            var event = new HttpCall();
            event.operation = route.name();
            long start = System.nanoTime();
            event.begin();
            try {
                call(api, route, seq);
                event.success = true;
            } finally {
                event.end();
                event.commit();
            }
            long bucket = (System.nanoTime() - start) / BUCKET_NANOS;
            samples[route.ordinal()][(int) Math.min(bucket, LATENCY_BUCKETS - 1)]++;
        }
        return samples;
    }

    private static void call(HttpbinApi api, Route route, int sequence) throws IOException, InterruptedException {
        switch (route) {
            case SEARCH -> {
                var request = SEARCH_REQUESTS[sequence % SEARCH_REQUESTS.length];
                var response = api.search(request);
                var args = response.args();
                if (args == null || !hasValue(args.query(), SEARCH) || !hasValue(args.page(), request.page())) {
                    throw new IOException("Unexpected search response: " + response);
                }
            }
            case SUBMIT_EVENT -> {
                var response = api.submitEvent(SUBMIT_EVENT_REQUEST);
                var json = response.json();
                if (!"POST".equals(response.method()) || json == null
                        || !EVENT.equals(json.event()) || !MESSAGE.equals(json.message())) {
                    throw new IOException("Unexpected event response: " + response);
                }
            }
            case READ_WITH_DELAY -> {
                var response = api.readWithDelay(DELAY_REQUEST);
                if (response.url() == null || !response.url().endsWith("/delay/0.025")) {
                    throw new IOException("Unexpected delayed response: " + response);
                }
            }
        }
    }

    private static boolean hasValue(List<String> values, String expected) {
        return values != null && values.size() == 1 && expected.equals(values.getFirst());
    }

    private static void report(long[][] samples, boolean includeDelay, double elapsed) {
        long requests = 0;
        for (Route route : Route.values()) {
            if (!includeDelay && route == Route.READ_WITH_DELAY) continue;
            long[] histogram = samples[route.ordinal()];
            long count = 0;
            for (long bucket : histogram) count += bucket;
            if (count == 0) throw new IllegalStateException("No measured calls for " + route);
            requests += count;
            System.out.printf("%-16s %,8d requests  p50 %7s  p95 %7s  p99 %7s%n", route, count,
                    percentile(histogram, count, 50), percentile(histogram, count, 95),
                    percentile(histogram, count, 99));
        }
        System.out.printf("%,d requests in %.2f s (%,.0f req/s)%n", requests, elapsed, requests / elapsed);
    }

    private static String percentile(long[] histogram, long count, int percentile) {
        long target = (count * percentile + 99) / 100;
        long seen = 0;
        for (int i = 0; i < histogram.length - 1; i++) {
            seen += histogram[i];
            if (seen >= target) return String.format("<%.1f ms", (i + 1) / 10.0);
        }
        return ">=10 s";
    }

    @Name("buildapi.HttpCall")
    @Label("Generated API HTTP call")
    @StackTrace(false)
    @Threshold("0 ms")
    static class HttpCall extends Event {
        @Label("Operation") String operation;
        @Label("Success") boolean success;
    }
}
