/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.launcher.it;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.saiku.launcher.SaikuLauncher;

/**
 * saiku#2782: a restart keeps the sessions (saiku#1859), but not those of the former password.
 *
 * <p>Each server is a process of its own. A server sets system properties and static fields, so a
 * second one in this JVM would break the server that the other tests share.
 */
public class SessionsAfterUserChangeIT {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void aSessionSurvivesARestartButNotANewPassword() throws Exception {
        Path home = folder.newFolder("home").toPath();
        String cookie;
        try (Saiku server = new Saiku(home, "first-long-Passw0rd")) {
            HttpResponse<String> login = send(HttpRequest.newBuilder(server.uri("session"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("username=admin&password=first-long-Passw0rd")));
            assertEquals(200, login.statusCode());
            cookie = login.headers().allValues("Set-Cookie").stream()
                    .filter(c -> c.startsWith("JSESSIONID="))
                    .reduce((a, b) -> b)
                    .orElseThrow()
                    .split(";")[0];
            assertEquals(200, server.statusWith(cookie));
        }
        try (Saiku server = new Saiku(home, "first-long-Passw0rd")) {
            assertEquals("after a plain restart", 200, server.statusWith(cookie));
        }
        try (Saiku server = new Saiku(home, "second-long-Passw0rd")) {
            assertEquals("after a password change", 401, server.statusWith(cookie));
        }
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static final class Saiku implements AutoCloseable {
        private final int port;
        private final Process process;

        Saiku(Path home, String password) throws Exception {
            try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                port = socket.getLocalPort();
            }
            List<String> command = new ArrayList<>();
            command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
            ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                    .filter(a -> a.startsWith("--add-"))
                    .forEach(command::add);
            command.add("-Dsaiku.admin.password=" + password);
            command.addAll(List.of(
                    "-cp",
                    System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                    SaikuLauncher.class.getName(),
                    "serve",
                    "--host",
                    "127.0.0.1",
                    "--port",
                    String.valueOf(port),
                    "--home",
                    home.toString()));
            Path log = home.resolveSibling("server-" + port + ".log");
            process = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile())
                    .start();
            try {
                long end = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
                while (!ready()) {
                    assertTrue(
                            "the server did not start:\n" + Files.readString(log),
                            process.isAlive() && System.nanoTime() < end);
                    Thread.sleep(250);
                }
            } catch (Throwable e) {
                close();
                throw e;
            }
        }

        private boolean ready() throws Exception {
            try {
                return statusWith("none=") == 401;
            } catch (IOException e) {
                return false;
            }
        }

        URI uri(String path) {
            return URI.create("http://127.0.0.1:" + port + "/rest/saiku/" + path);
        }

        int statusWith(String cookie) throws Exception {
            return send(HttpRequest.newBuilder(uri("admin/jobs"))
                            .header("Cookie", cookie)
                            .GET())
                    .statusCode();
        }

        /** Stops the server the way an operator does, so that it stores the sessions. */
        @Override
        public void close() throws InterruptedException {
            process.destroy();
            if (!process.waitFor(1, TimeUnit.MINUTES)) {
                process.destroyForcibly().waitFor();
            }
        }
    }
}
