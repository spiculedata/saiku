/*
 *   Copyright 2027 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.olap.ai.ask;

import static org.junit.Assert.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** saiku#2796: a provider decides neither how much nor how long it sends. Real HTTP, on this machine. */
public class NlAskResponseLimitsTest {

    private final CountDownLatch finished = new CountDownLatch(1);
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private HttpServer server;

    @Before
    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(threads);
        server.createContext("/long", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                byte[] line = (": " + "x".repeat(65_000) + "\n").getBytes(StandardCharsets.UTF_8);
                for (int i = 0; i < 80; i++) {
                    out.write(line);
                }
            } catch (IOException e) {
                // the client has hung up, as it should
            }
        });
        server.createContext("/stalls", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(": wait\n".getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            try {
                finished.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        server.start();
    }

    @After
    public void stop() {
        finished.countDown();
        server.stop(0);
        threads.shutdownNow();
    }

    private AbstractNlAskProvider provider(String path, Duration timeout) {
        String endpoint = "http://" + server.getAddress().getHostString() + ":"
                + server.getAddress().getPort() + path;
        return new OpenAINlAskProvider(
                new OpenAINlAskProvider.Config("k", "m", endpoint, 0.0, 100, timeout), HttpClient.newHttpClient());
    }

    private static NlAskRequest question() {
        return new NlAskRequest(
                new org.saiku.service.olap.ai.AiCubeRef("c", "f", "s", "Sales"), "show sales", "{}", "{}", List.of());
    }

    private static void assertTransportError(NlAskResponse response) {
        assertTrue(response.degraded());
        assertTrue(response.reason(), response.reason().startsWith("Transport error"));
    }

    @Test(timeout = 20_000)
    public void anAnswerWithoutEndIsCutOff() {
        AbstractNlAskProvider provider = provider("/long", Duration.ofSeconds(15));
        assertTransportError(provider.ask(question()));
        assertTransportError(provider.askStreaming(question(), NlAskStreamListener.NOOP));
    }

    @Test(timeout = 10_000)
    public void aBufferedAnswerThatStopsInTheMiddleEnds() {
        assertTransportError(provider("/stalls", Duration.ofMillis(500)).ask(question()));
    }

    @Test(timeout = 10_000)
    public void aStreamThatStopsInTheMiddleEnds() {
        assertTransportError(
                provider("/stalls", Duration.ofMillis(500)).askStreaming(question(), NlAskStreamListener.NOOP));
    }
}
