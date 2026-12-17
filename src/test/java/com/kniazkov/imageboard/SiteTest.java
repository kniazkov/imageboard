/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public final class SiteTest {
    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void servesPagesInJsonOrderWithoutExposingDataAndReleasesPort() throws Exception {
        final Path directory = temporary.getRoot().toPath();
        final Path config = directory.resolve("imageboard.json");
        final int port = freePort();
        final String settings = Files.readString(Path.of("imageboard.json"))
                .replace("8080", Integer.toString(port))
                .replace("\n  ]", """
                        , {"code":"tech","title":"Tech","description":"Things","capacity":20,"bumpLimit":0}
                          ]""");
        Files.writeString(config, settings);
        Files.writeString(Files.createDirectories(directory.resolve("data")).resolve("imageboard.sqlite"), "PRIVATE");
        Files.writeString(Files.createDirectories(directory.resolve("uploads")).resolve("canary.txt"), "PRIVATE");
        try (HttpClient http = HttpClient.newHttpClient(); Site site = Site.start(config)) {
            final var index = request(http, site.port(), "/");
            assertEquals(200, index.statusCode());
            assertTrue(index.body().contains("lang=\"ru\""));
            assertTrue(index.body().indexOf("href=\"/b\"") >= 0);
            assertTrue(index.body().indexOf("href=\"/tech\"") > index.body().indexOf("href=\"/b\""));
            final var board = request(http, site.port(), "/b");
            assertEquals(200, board.statusCode());
            assertTrue(board.body().contains("Рандом"));
            assertTrue(board.body().contains("href=\"/\""));
            for (String path : new String[]{"/imageboard.json", "/data/imageboard.sqlite", "/uploads/canary.txt"}) {
                final var denied = request(http, site.port(), path);
                assertEquals(path, 404, denied.statusCode());
                assertFalse(denied.body().contains("PRIVATE"));
            }
        }
        // Reusing the exact port on a second start also verifies release.
        Files.writeString(config, settings.replace("\"ru\"", "\"en\""));
        try (HttpClient http = HttpClient.newHttpClient(); Site site = Site.start(config)) {
            assertEquals(port, site.port());
            assertTrue(request(http, port, "/").body().contains("lang=\"en\""));
            assertTrue(request(http, port, "/b").body().contains("All boards"));
        }
    }

    @Test
    public void rejectsEmptyBoardsWithoutClaimingPort() throws Exception {
        final int port = freePort();
        final Path config = temporary.newFile("empty.json").toPath();
        Files.writeString(config, Files.readString(Path.of("imageboard.json"))
                .replace("8080", Integer.toString(port))
                .replaceFirst("(?s)\"boards\": \\[.*?\\]", "\"boards\": []"));
        assertTrue(assertThrows(IOException.class, () -> Site.start(config)).getMessage().contains("boards"));
        try (ServerSocket socket = new ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"))) {
            assertEquals(port, socket.getLocalPort());
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    private static HttpResponse<String> request(HttpClient http, int port, String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
