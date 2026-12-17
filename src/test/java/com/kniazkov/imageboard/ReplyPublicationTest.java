/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.db.DataRecord;
import com.kniazkov.widgets.db.persistence.PersistenceException;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static com.kniazkov.imageboard.BoardData.*;
import static org.junit.Assert.*;

public final class ReplyPublicationTest {
    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void replySupportsAllContentCombinationsAndRechecksVisibilityAndBlocks() throws Exception {
        final Configuration config = config();
        final PageContext reader = peer("192.0.2.3");
        final PageContext admin = peer("127.0.0.1");
        try (BoardData data = BoardData.open(config.storage().database())) {
            final var policy = new Moderation(data, config.moderatorIp());
            final var service = new ThreadPublication(config, data, policy);
            final var image = service.images().store(upload());
            final UUID id = create(service, reader, "b", image);
            final var form = service.prepareReply(reader, id);
            assertThrows(IllegalArgumentException.class, () -> service.prepareReply(reader, UUID.randomUUID()));
            assertThrows(IllegalArgumentException.class, () -> form.publish(" ", List.of()));
            assertThrows(IllegalArgumentException.class, () -> form.publish("a".repeat(5001), List.of(image)));
            assertThrows(IllegalArgumentException.class, () -> form.publish("body", List.of(image, image)));
            assertThrows(IllegalArgumentException.class, () -> form.publish("body", Collections.singletonList(null)));

            final var edit = thread(data, id).edit();
            edit.model(HIDDEN).setData(true);
            edit.commit();
            assertThrows(IllegalArgumentException.class, () -> form.publish("body", List.of()));
            assertThrows(IllegalArgumentException.class, () -> service.prepareReply(reader, id));
            assertNotNull(service.prepareReply(admin, id));
            final var visible = thread(data, id).edit();
            visible.model(HIDDEN).setData(false);
            visible.commit();
            policy.setBlocked(admin, data.messages(id).getRecords().getFirst().getId(), true);
            assertThrows(SecurityException.class, () -> form.publish("body", List.of()));
            assertEquals(1, number(data));
            assertEquals(0, thread(data, id).model(REPLIES).getData().intValue());
            policy.setBlocked(admin, data.messages(id).getRecords().getFirst().getId(), false);

            final String boundary = "a".repeat(4999) + "🐐";
            final var text = form.publish(boundary, List.of());
            assertEquals(text, form.publish(boundary, List.of()));
            final var onlyImage = service.prepareReply(reader, id).publish(null, List.of(image));
            final var both = service.prepareReply(reader, id).publish("both", List.of(image));
            assertEquals(List.of(2, 3, 4), List.of(text.number(), onlyImage.number(), both.number()));
            final var messages = data.messages(id).getRecords();
            assertEquals(boundary, messages.get(1).model(BODY).getData());
            assertTrue(messages.get(1).model(IMAGE).getData().isEmpty());
            assertTrue(messages.get(1).model(THUMBNAIL).getData().isEmpty());
            assertTrue(messages.get(2).model(BODY).getData().isEmpty());
            assertEquals(image.main().key(), messages.get(2).model(IMAGE).getData());
            assertEquals("both", messages.getLast().model(BODY).getData());
            assertEquals(image.thumbnail().key(), messages.getLast().model(THUMBNAIL).getData());
            assertEquals("192.0.2.3", messages.getLast().model(IP).getData());
            assertEquals(3, thread(data, id).model(REPLIES).getData().intValue());
        }
    }

    @Test
    public void olderThreadsReturnOnlyWithinTheirOwnBoardLimit() throws Exception {
        final Configuration config = config();
        final PageContext reader = peer("192.0.2.4");
        try (BoardData data = BoardData.open(config.storage().database())) {
            final var service = new ThreadPublication(config, data, new Moderation(data, config.moderatorIp()));
            final var image = service.images().store(upload());
            final UUID a = create(service, reader, "b", image);
            final UUID b = create(service, reader, "b", image);
            final UUID c = create(service, reader, "b", image);
            final UUID t1 = create(service, reader, "tech", image);
            final UUID t2 = create(service, reader, "tech", image);
            assertEquals(List.of(c, b), topTwo(data, "b"));
            final var first = service.prepareReply(reader, a).publish("first", List.of());
            assertEquals(List.of(a, c), topTwo(data, "b"));
            assertEquals(first.number(), thread(data, a).model(BUMP_KEY).getData().intValue());
            final var second = service.prepareReply(reader, a).publish("second", List.of());
            assertEquals(second.number(), thread(data, a).model(BUMP_KEY).getData().intValue());
            final UUID d = create(service, reader, "b", image);
            final UUID e = create(service, reader, "b", image);
            assertEquals(List.of(e, d), topTwo(data, "b"));
            service.prepareReply(reader, a).publish("third", List.of());
            assertEquals(second.number(), thread(data, a).model(BUMP_KEY).getData().intValue());
            assertEquals(3, thread(data, a).model(REPLIES).getData().intValue());
            assertEquals(List.of(e, d), topTwo(data, "b"));
            service.prepareReply(reader, t1).publish("no bump", List.of());
            assertEquals(List.of(t2, t1), topTwo(data, "tech"));
        }
    }

    @Test
    public void concurrentRepliesAtLimitBumpOnceAndRollbackDoesNotConsumeNumber() throws Exception {
        final Configuration config = config();
        final PageContext reader = peer("192.0.2.5");
        final UUID id;
        try (BoardData data = BoardData.open(config.storage().database());
             var workers = Executors.newFixedThreadPool(2)) {
            final var service = new ThreadPublication(config, data, new Moderation(data, config.moderatorIp()));
            final var image = service.images().store(upload());
            id = create(service, reader, "b", image);
            final UUID other = create(service, reader, "b", image);
            final var first = service.prepareReply(reader, id).publish("first", List.of());
            final UUID latest = create(service, reader, "b", image);
            final var rejected = service.prepareReply(reader, id);
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + config.storage().database());
                 var sql = connection.createStatement()) {
                sql.execute("CREATE TRIGGER reject_reply BEFORE INSERT ON db_record"
                        + " WHEN NEW.store_name = 'messages' BEGIN SELECT RAISE(ABORT, 'fixture'); END");
                assertThrows(PersistenceException.class, () -> rejected.publish("second", List.of()));
                assertEquals(4, number(data));
                assertEquals(1, thread(data, id).model(REPLIES).getData().intValue());
                assertEquals(first.number(), thread(data, id).model(BUMP_KEY).getData().intValue());
                assertEquals(List.of(latest, id), topTwo(data, "b"));
                sql.execute("DROP TRIGGER reject_reply");
            }
            final var start = new CountDownLatch(1);
            final var parallel = service.prepareReply(reader, id);
            final var a = workers.submit(() -> {
                start.await();
                return rejected.publish("second", List.of());
            });
            final var b = workers.submit(() -> {
                start.await();
                return parallel.publish("another", List.of());
            });
            start.countDown();
            final int one = a.get(5, TimeUnit.SECONDS).number();
            final int two = b.get(5, TimeUnit.SECONDS).number();
            assertEquals(List.of(5, 6), List.of(one, two).stream().sorted().toList());
            assertEquals(6, number(data));
            assertEquals(5, thread(data, id).model(BUMP_KEY).getData().intValue());
            assertEquals(3, thread(data, id).model(REPLIES).getData().intValue());
            assertEquals(List.of(id, latest), topTwo(data, "b"));
            assertEquals(0, thread(data, other).model(REPLIES).getData().intValue());
        }
        try (BoardData data = BoardData.open(config.storage().database())) {
            assertEquals(List.of(1, 3, 5, 6), data.messages(id).getRecords().stream()
                    .map(row -> row.model(NUMBER).getData()).toList());
            assertEquals(6, number(data));
            assertEquals(3, thread(data, id).model(REPLIES).getData().intValue());
        }
    }

    private static UUID create(ThreadPublication service, PageContext peer, String board, AttachmentImages.Copies image)
            throws IOException {
        return service.prepare(peer, board).publish("Thread", "First post", List.of(image)).threadId();
    }

    private static DataRecord thread(BoardData data, UUID id) {
        return data.store(THREADS).getRecord(id);
    }

    private static List<UUID> topTwo(BoardData data, String board) {
        return data.threads(board).getRecords().stream().limit(2).map(DataRecord::getId).toList();
    }

    private static int number(BoardData data) {
        return data.store(SEQUENCE).getRecords().getFirst().model(LAST_NUMBER).getData();
    }

    private Configuration config() throws IOException {
        final Path config = temporary.getRoot().toPath().resolve("app.json");
        final String defaults = Files.readString(Path.of("imageboard.json"));
        final String tech = """
                {"code":"tech","title":"Техника","description":"Другое","capacity":2,"bumpLimit":0}
                """;
        Files.writeString(config, defaults.replace("\"capacity\": 100", "\"capacity\": 2")
                .replace("\"bumpLimit\": 500", "\"bumpLimit\": 2")
                .replace("\"boards\": [", "\"boards\": [" + tech + ","));
        return Configuration.load(config);
    }

    private Path upload() throws IOException {
        final Path path = Files.createTempFile(temporary.getRoot().toPath(), "fixture", ".png");
        ImageIO.write(new BufferedImage(12, 8, BufferedImage.TYPE_INT_ARGB), "png", path.toFile());
        return path;
    }

    private static PageContext peer(String ip) throws IOException {
        final InetAddress address = InetAddress.getByName(ip);
        return new PageContext() {
            @Override
            public Optional<InetAddress> getRemoteAddress() {
                return Optional.of(address);
            }
        };
    }
}
