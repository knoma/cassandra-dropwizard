import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reactive on both ends: reads GET /person/export/reactive through the JDK's own Reactive Streams interfaces
 * ({@link Flow}), the same contract the server uses to read from Cassandra.
 * <p>
 * {@link PacedSubscriber} asks for {@code rowsPerSecond / 10} lines every 100ms and never more, so the client
 * reads exactly as fast as it asks. The JDK HTTP client then stops reading the socket, TCP stops the server, the
 * server's BlockingSubscriber stops requesting rows, and the driver stops fetching pages. Every second it prints
 * how many rows it has received next to how many the server has read from Cassandra and written
 * ({@code person-export.rows} in /metrics). With backpressure, the server stays a roughly constant number of rows
 * ahead (what the buffers between them hold) instead of racing to the end.
 * <p>
 * Needs no dependencies. It reads from the demo app, so load a table large enough to outgrow those buffers first:
 * <pre>
 *   docker compose --profile demo up -d
 *   ./examples/backpressure.sh load
 *   java examples/ReactiveClient.java                      # 5000 rows/s, the demo app on 9100/9101
 *   java examples/ReactiveClient.java 2000 http://host:9100 http://host:9101
 *   ./examples/backpressure.sh clean
 * </pre>
 */
public class ReactiveClient {

    public static void main(String[] args) throws Exception {
        int rowsPerSecond = args.length > 0 ? Integer.parseInt(args[0]) : 5000;
        String base = args.length > 1 ? args[1] : "http://localhost:9100";
        String admin = args.length > 2 ? args[2] : "http://localhost:9101";

        HttpClient http = HttpClient.newHttpClient();
        long serverBefore = serverRows(http, admin);
        PacedSubscriber lines = new PacedSubscriber(rowsPerSecond);
        CompletableFuture<HttpResponse<Void>> response = http.sendAsync(
                HttpRequest.newBuilder(URI.create(base + "/person/export/reactive")).build(),
                HttpResponse.BodyHandlers.fromLineSubscriber(lines));

        System.out.printf("Reading %s/person/export/reactive at %,d rows/s%n%n", base, rowsPerSecond);
        System.out.printf("%5s %15s %15s %12s%n", "time", "client rows", "server rows", "ahead");
        for (int second = 1; !lines.done.isDone(); second++) {
            try {
                lines.done.get(1, TimeUnit.SECONDS);
            } catch (TimeoutException stillRunning) {
                // print progress below
            } catch (ExecutionException failed) {
                break; // reported after the loop
            }
            long client = lines.received.get();
            long server = serverRows(http, admin) - serverBefore;
            System.out.printf("%4ds %,15d %,15d %,12d%n", second, client, server, server - client);
        }
        int status = response.get().statusCode();
        lines.done.get(); // rethrows a failed stream
        System.out.printf("%nDone: HTTP %d, %,d rows%n", status, lines.received.get());
    }

    /** Requests lines at a fixed rate: demand is the only thing that makes data flow. */
    static final class PacedSubscriber implements Flow.Subscriber<String> {
        final AtomicLong received = new AtomicLong();
        final CompletableFuture<Void> done = new CompletableFuture<>();
        private final long perTick;
        private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor();

        PacedSubscriber(int rowsPerSecond) {
            this.perTick = Math.max(1, rowsPerSecond / 10);
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            ticker.scheduleAtFixedRate(() -> subscription.request(perTick), 0, 100, TimeUnit.MILLISECONDS);
        }

        @Override
        public void onNext(String line) {
            received.incrementAndGet(); // one person per NDJSON line
        }

        @Override
        public void onError(Throwable error) {
            ticker.shutdownNow();
            done.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            ticker.shutdownNow();
            done.complete(null);
        }
    }

    private static final Pattern ROWS = Pattern.compile("\"person-export\\.rows\":\\{\"count\":(\\d+)");

    /** person-export.rows from the admin port's /metrics. */
    private static long serverRows(HttpClient http, String admin) throws Exception {
        String metrics = http.send(HttpRequest.newBuilder(URI.create(admin + "/metrics")).build(),
                HttpResponse.BodyHandlers.ofString()).body();
        Matcher m = ROWS.matcher(metrics);
        return m.find() ? Long.parseLong(m.group(1)) : 0;
    }
}
