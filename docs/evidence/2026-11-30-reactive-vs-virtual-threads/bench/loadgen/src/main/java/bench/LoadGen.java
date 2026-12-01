package bench;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Closed-loop load: N workers, each sends a request, waits for the answer, sends the next; no think
 * time. The same generator, settings and machine for every approach. Prints one CSV line:
 * requests,errors,rps,p50ms,p90ms,p99ms,maxms
 */
public final class LoadGen {

    public static void main(String[] args) throws Exception {
        String base = args[0];            // e.g. http://localhost:8080/db or http://localhost:8080/remote
        int concurrency = Integer.parseInt(args[1]);
        int warmupSec = Integer.parseInt(args[2]);
        int durationSec = Integer.parseInt(args[3]);
        boolean randomId = base.endsWith("/db");

        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(30)).build();
        AtomicBoolean recording = new AtomicBoolean(false);
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicLong errors = new AtomicLong();
        List<long[]> perWorker = new ArrayList<>();
        int[] counts = new int[concurrency];
        List<Thread> threads = new ArrayList<>();

        for (int w = 0; w < concurrency; w++) {
            long[] samples = new long[2_000_000 / Math.max(1, concurrency / 50) + 10_000];
            perWorker.add(samples);
            int worker = w;
            threads.add(Thread.ofVirtual().start(() -> {
                while (running.get()) {
                    String url = randomId ? base + "/" + (1 + ThreadLocalRandom.current().nextInt(10_000)) : base;
                    HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60)).GET().build();
                    long start = System.nanoTime();
                    boolean ok;
                    try {
                        HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
                        ok = response.statusCode() == 200;
                    } catch (Exception e) {
                        ok = false;
                    }
                    long micros = (System.nanoTime() - start) / 1_000;
                    if (recording.get()) {
                        if (!ok) {
                            errors.incrementAndGet();
                        } else if (counts[worker] < samples.length) {
                            samples[counts[worker]++] = micros;
                        }
                    }
                }
            }));
        }
        Thread.sleep(warmupSec * 1000L);
        recording.set(true);
        long t0 = System.nanoTime();
        Thread.sleep(durationSec * 1000L);
        recording.set(false);
        double seconds = (System.nanoTime() - t0) / 1e9;
        running.set(false);
        for (Thread t : threads) {
            t.join(70_000);
        }
        int total = 0;
        for (int c : counts) {
            total += c;
        }
        long[] all = new long[total];
        int at = 0;
        for (int w = 0; w < concurrency; w++) {
            System.arraycopy(perWorker.get(w), 0, all, at, counts[w]);
            at += counts[w];
        }
        Arrays.sort(all);
        System.out.printf("%d,%d,%.0f,%.1f,%.1f,%.1f,%.1f%n", total, errors.get(), total / seconds,
                pct(all, 50), pct(all, 90), pct(all, 99), all.length == 0 ? 0 : all[all.length - 1] / 1000.0);
        System.exit(0);
    }

    private static double pct(long[] sorted, double p) {
        if (sorted.length == 0) {
            return 0;
        }
        int index = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(index, sorted.length - 1))] / 1000.0;
    }
}
