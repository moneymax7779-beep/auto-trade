package com.autotrade.exec.app;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import com.autotrade.news.FeedParser;

/**
 * Reads one feed: a conditional GET (ETag / Last-Modified, so an unchanged feed costs a 304), a timeout, at most
 * {@link FeedParser#MAX_BYTES}, redirects followed only to https. No cookies, no credentials, nothing about the user is
 * sent: a fixed, generic user agent.
 */
class NewsFetcher {

    record Result(int status, byte[] body, String etag, String lastModified) {

        boolean notModified() {
            return status == 304;
        }
    }

    private final HttpClient client;
    private final String userAgent;
    private final Duration timeout;

    NewsFetcher(String userAgent, Duration timeout) {
        this.client = HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NORMAL).build();
        this.userAgent = userAgent;
        this.timeout = timeout;
    }

    /** Reads the body on its own (virtual) thread, so a deadline can cut a server that sends it slowly. */
    private static final java.util.concurrent.ExecutorService BODY = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();

    /**
     * The feed, or 304. Review 2 Dec 2026: {@code HttpRequest.timeout} covers only the headers of a streamed body, so the
     * whole read (headers and body) has one deadline of twice the timeout; past it the stream is closed and an
     * IOException is recorded as the source's failure.
     */
    Result fetch(URI url, String etag, String lastModified) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(url).timeout(timeout).header("User-Agent", userAgent)
                .header("Accept", "application/rss+xml, application/atom+xml, application/xml;q=0.9, text/xml;q=0.8, */*;q=0.5");
        if (etag != null) {
            b.header("If-None-Match", etag);
        }
        if (lastModified != null) {
            b.header("If-Modified-Since", lastModified);
        }
        long deadline = System.nanoTime() + timeout.multipliedBy(2).toNanos();
        HttpResponse<InputStream> r;
        try {
            r = client.sendAsync(b.GET().build(), HttpResponse.BodyHandlers.ofInputStream())
                    .get(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            throw e.getCause() instanceof IOException io ? io : new IOException(String.valueOf(e.getCause()), e.getCause());
        } catch (java.util.concurrent.TimeoutException e) {
            throw new IOException("no answer in " + timeout.toSeconds() + " s");
        }
        InputStream in = r.body();
        try (in) {
            if (!"https".equals(r.uri().getScheme())) {
                throw new IOException("redirected off https to " + r.uri().getHost());
            }
            if (r.statusCode() == 304) {
                return new Result(304, new byte[0], etag, lastModified);
            }
            if (r.statusCode() != 200) {
                throw new IOException("HTTP " + r.statusCode());
            }
            java.util.concurrent.Future<byte[]> read = BODY.submit(() -> in.readNBytes(FeedParser.MAX_BYTES + 1));
            byte[] body;
            try {
                body = read.get(Math.max(1, deadline - System.nanoTime()), java.util.concurrent.TimeUnit.NANOSECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                read.cancel(true);
                throw new IOException("feed body not read in " + timeout.multipliedBy(2).toSeconds() + " s");
            } catch (java.util.concurrent.ExecutionException e) {
                throw e.getCause() instanceof IOException io ? io : new IOException(String.valueOf(e.getCause()));
            }
            if (body.length > FeedParser.MAX_BYTES) {
                throw new IOException("feed larger than " + FeedParser.MAX_BYTES + " bytes");
            }
            return new Result(200, body, r.headers().firstValue("ETag").orElse(null),
                    r.headers().firstValue("Last-Modified").orElse(null));
        }
    }
}
