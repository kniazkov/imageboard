/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.PageContext;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public final class AttachmentDeliveryTest {
    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void servesExactStoredVariantsAndNeverCachesVisibilityDecisions() throws Exception {
        final Path config = configuration();
        final Configuration settings = Configuration.load(config);
        final var moderator = peer("127.0.0.2");
        final var visitor = peer("127.0.0.1");
        try (Site site = Site.start(config);
             HttpClient reader = client("127.0.0.1");
             HttpClient admin = client("127.0.0.2")) {
            final var policy = new Moderation(site.records(), settings.moderatorIp());
            final var image = site.threads().images().store(upload());
            final var id = site.threads().prepare(visitor, "b").publish("Synthetic topic", "First post", List.of(image)).threadId();
            // The thread falls outside the test board's visible capacity but its file can still be read.
            site.threads().prepare(visitor, "b").publish("Newer topic", "First post", List.of(image));
            assertNotEquals(id, site.records().threads("b").getRecords().getFirst().getId());
            final var message = site.records().messages(id).getRecords().getFirst().getId();
            final String main = AttachmentDelivery.url(message, AttachmentDelivery.Variant.MAIN);
            final String thumb = AttachmentDelivery.url(message, AttachmentDelivery.Variant.THUMBNAIL);
            final byte[] original = Files.readAllBytes(settings.storage().images().resolve(image.main().key()));
            final byte[] thumbnail = Files.readAllBytes(settings.storage().images().resolve(image.thumbnail().key()));
            assertTrue(original.length != thumbnail.length);
            assertSuccess(get(reader, site, main), original, "image/png");
            assertSuccess(get(reader, site, thumb), thumbnail, "image/png");
            assertSuccess(get(admin, site, thumb), thumbnail, "image/png");

            policy.setMessageHidden(moderator, message, true);
            assertMissing(get(reader, site, main));
            assertMissing(get(reader, site, thumb));
            assertSuccess(get(admin, site, main), original, "image/png");
            assertSuccess(get(admin, site, thumb), thumbnail, "image/png");

            policy.setMessageHidden(moderator, message, false);
            assertSuccess(get(reader, site, main), original, "image/png");
            policy.setThreadHidden(moderator, id, true);
            assertMissing(get(reader, site, main));
            assertMissing(get(reader, site, thumb));
            assertSuccess(get(admin, site, main), original, "image/png");
            assertSuccess(get(admin, site, thumb), thumbnail, "image/png");

            policy.setThreadHidden(moderator, id, false);
            assertSuccess(get(reader, site, main), original, "image/png");
            assertSuccess(get(reader, site, thumb), thumbnail, "image/png");

            assertMissing(get(reader, site, AttachmentDelivery.url(UUID.randomUUID(), AttachmentDelivery.Variant.MAIN)));
            assertMissing(get(reader, site, main.replace("/main", "/preview")));
            assertMissing(get(reader, site, main + "/image.png"));
            assertEquals(404, get(reader, site, "/uploads/" + image.main().key()).statusCode());
            Files.delete(settings.storage().images().resolve(image.thumbnail().key()));
            assertMissing(get(reader, site, thumb));
            assertSuccess(get(reader, site, main), original, "image/png");
        }
    }

    @Test
    public void reportsJpegFromStoredBytesRatherThanSourceFilename() throws Exception {
        final Path config = configuration();
        final Configuration settings = Configuration.load(config);
        try (Site site = Site.start(config); HttpClient reader = client("127.0.0.1")) {
            final Path source = temporary.getRoot().toPath().resolve("opaque-input.bin");
            ImageIO.write(new BufferedImage(12, 8, BufferedImage.TYPE_INT_RGB), "jpeg", source.toFile());
            final var image = site.threads().images().store(source);
            final var id = site.threads().prepare(peer("127.0.0.1"), "b")
                    .publish("JPEG topic", "First post", List.of(image)).threadId();
            final var message = site.records().messages(id).getRecords().getFirst().getId();
            assertSuccess(get(reader, site, AttachmentDelivery.url(message, AttachmentDelivery.Variant.MAIN)),
                    Files.readAllBytes(settings.storage().images().resolve(image.main().key())), "image/jpeg");
        }
    }

    private Path configuration() throws Exception {
        final Path config = temporary.getRoot().toPath().resolve("app.json");
        final int port;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        final String defaults = Files.readString(Path.of("imageboard.json"));
        Files.writeString(config, defaults.replace("8080", Integer.toString(port))
                .replace("\"moderatorIp\": \"127.0.0.1\"", "\"moderatorIp\": \"127.0.0.2\"")
                .replace("\"maxWidth\": 300", "\"maxWidth\": 4").replace("\"capacity\": 100", "\"capacity\": 1"));
        return config;
    }

    private Path upload() throws Exception {
        final Path path = temporary.getRoot().toPath().resolve("fixture.png");
        final BufferedImage image = new BufferedImage(12, 8, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(3, 5, 0xffff1144);
        ImageIO.write(image, "png", path.toFile());
        return path;
    }

    private static HttpClient client(String ip) throws Exception {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).localAddress(InetAddress.getByName(ip))
                .connectTimeout(Duration.ofSeconds(4)).build();
    }

    private static PageContext peer(String ip) throws Exception {
        final InetAddress address = InetAddress.getByName(ip);
        return new PageContext() {
            @Override
            public Optional<InetAddress> getRemoteAddress() {
                return Optional.of(address);
            }
        };
    }

    private static HttpResponse<byte[]> get(HttpClient client, Site site, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + site.port() + path))
                .timeout(Duration.ofSeconds(5)).header("If-None-Match", "\"previous\"").GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private static void assertSuccess(HttpResponse<byte[]> response, byte[] bytes, String type) {
        assertEquals(200, response.statusCode());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals(type, response.headers().firstValue("Content-Type").orElseThrow());
        assertTrue(response.headers().firstValue("ETag").isEmpty());
        assertArrayEquals(bytes, response.body());
    }

    private static void assertMissing(HttpResponse<byte[]> response) {
        assertEquals(404, response.statusCode());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        assertArrayEquals(new byte[0], response.body());
    }
}
