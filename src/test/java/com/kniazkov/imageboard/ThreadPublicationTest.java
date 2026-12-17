/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.db.persistence.PersistenceException;
import com.kniazkov.widgets.db.persistence.RecoveryRequiredException;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static com.kniazkov.imageboard.BoardData.*;
import static org.junit.Assert.*;

public final class ThreadPublicationTest {
    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void validatesBeforeWritingAndReturnsSameResultOnDoubleConfirmation() throws Exception {
        final Configuration config = configuration();
        try (BoardData data = BoardData.open(config.storage().database())) {
            final var moderation = new Moderation(data, config.moderatorIp());
            final var publication = new ThreadPublication(config, data, moderation);
            final var confirmation = publication.prepare(peer("192.0.2.3"), "b");
            final var image = publication.images().store(upload());
            assertThrows(IllegalArgumentException.class, () -> publication.prepare(peer("192.0.2.3"), "absent"));
            assertThrows(IllegalArgumentException.class, () -> confirmation.publish(" ", "aaa", List.of(image)));
            assertThrows(IllegalArgumentException.class, () -> confirmation.publish("abc", "  ", List.of(image)));
            assertThrows(IllegalArgumentException.class, () -> confirmation.publish("1234", "aaa", List.of(image)));
            assertThrows(IllegalArgumentException.class, () -> confirmation.publish("abc", "12345", List.of(image)));
            assertThrows(IllegalArgumentException.class, () -> confirmation.publish("abc", "body", List.of()));
            assertThrows(IllegalArgumentException.class, () -> confirmation.publish("abc", "body", List.of(image, image)));
            assertThrows(IllegalArgumentException.class,
                    () -> confirmation.publish("abc", "body", Collections.singletonList(null)));
            assertThrows(SecurityException.class,
                    () -> publication.prepare(new PageContext(), "b").publish("abc", "body", List.of(image)));
            assertEmpty(data);

            final var posted = confirmation.publish("ab🐐", "body", List.of(image));
            assertEquals(posted, confirmation.publish("ab🐐", "body", List.of(image)));
            final var thread = data.threads("b").getRecords().getFirst();
            assertEquals(posted.threadId(), thread.getId());
            assertEquals("ab🐐", thread.model(TITLE).getData());
            assertEquals(0, thread.model(REPLIES).getData().intValue());
            assertEquals(1, thread.model(BUMP_KEY).getData().intValue());
            assertEquals(1, thread.model(FIRST_NUMBER).getData().intValue());
            final var message = data.messages(posted.threadId()).getRecords().getFirst();
            assertEquals("192.0.2.3", message.model(IP).getData());
            assertEquals("body", message.model(BODY).getData());
            assertEquals(1, message.model(NUMBER).getData().intValue());
            assertEquals(image.main().key(), message.model(IMAGE).getData());
            assertEquals(image.thumbnail().key(), message.model(THUMBNAIL).getData());

            final var blocked = publication.prepare(peer("192.0.2.3"), "tech");
            moderation.setBlocked(peer(config.moderatorIp().getHostAddress()), message.getId(), true);
            assertThrows(SecurityException.class, () -> blocked.publish("abc", "body", List.of(image)));
            assertEquals(1, data.store(SEQUENCE).getRecords().getFirst().model(LAST_NUMBER).getData().intValue());
            assertTrue(data.threads("tech").getRecords().isEmpty());
        }
    }

    @Test
    public void concurrentConfirmationsUseOneDurableCounterAndOrderEachBoard() throws Exception {
        final Configuration config = configuration();
        try (BoardData data = BoardData.open(config.storage().database());
             var workers = Executors.newFixedThreadPool(8)) {
            final var publication = new ThreadPublication(config, data, new Moderation(data, config.moderatorIp()));
            final var image = publication.images().store(upload());
            final var start = new CountDownLatch(1);
            final var futures = new ArrayList<Future<ThreadPublication.Published>>();
            final var shared = publication.prepare(peer("192.0.2.4"), "b");
            for (int i = 0; i < 24; i++) {
                final var form = i < 2 ? shared : publication.prepare(peer("192.0.2.4"), i % 2 == 0 ? "b" : "tech");
                futures.add(workers.submit(() -> {
                    start.await();
                    return form.publish("abc", "body", List.of(image));
                }));
            }
            start.countDown();
            final var numbers = new ArrayList<Integer>();
            for (var future : futures) {
                numbers.add(future.get(10, TimeUnit.SECONDS).number());
            }
            assertEquals(futures.get(0).get(), futures.get(1).get());
            assertEquals(java.util.stream.IntStream.rangeClosed(1, 23).boxed().toList(),
                    numbers.stream().distinct().sorted().toList());
            for (String board : List.of("b", "tech")) {
                final var order = data.threads(board).getRecords().stream().map(row -> row.model(BUMP_KEY).getData()).toList();
                assertEquals(order.stream().sorted(Collections.reverseOrder()).toList(), order);
            }
            assertEquals(23, data.store(MESSAGES).getRecords().size());
            assertEquals(1, data.store(SEQUENCE).getRecords().size());
        }
        try (BoardData reopened = BoardData.open(config.storage().database())) {
            final var publication = new ThreadPublication(config, reopened, new Moderation(reopened, config.moderatorIp()));
            final var posted = publication.prepare(peer("192.0.2.4"), "tech")
                    .publish("abc", "body", List.of(publication.images().store(upload())));
            assertEquals(24, posted.number());
            assertEquals(posted.threadId(), reopened.threads("tech").getRecords().getFirst().getId());
        }
    }

    @Test
    public void missingCopyAndRejectedSqliteWriteLeaveNoPartialPublication() throws Exception {
        final Configuration config = configuration();
        try (BoardData data = BoardData.open(config.storage().database())) {
            final var publication = new ThreadPublication(config, data, new Moderation(data, config.moderatorIp()));
            final var form = publication.prepare(peer("192.0.2.5"), "b");
            final var missing = publication.images().store(upload());
            Files.delete(config.storage().images().resolve(missing.thumbnail().key()));
            assertThrows(IOException.class, () -> form.publish("abc", "body", List.of(missing)));
            assertEmpty(data);
            final var image = publication.images().store(upload());
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + config.storage().database());
                 var sql = connection.createStatement()) {
                sql.execute("CREATE TRIGGER reject_message BEFORE INSERT ON db_record"
                        + " WHEN NEW.store_name = 'messages' BEGIN SELECT RAISE(ABORT, 'fixture'); END");
                assertThrows(PersistenceException.class, () -> form.publish("abc", "body", List.of(image)));
                assertEmpty(data);
                sql.execute("DROP TRIGGER reject_message");
            }
            assertEquals(1, form.publish("abc", "body", List.of(image)).number());
        }
        try (BoardData data = BoardData.open(config.storage().database())) {
            assertEquals(1, data.store(THREADS).getRecords().size());
            assertEquals(1, data.store(MESSAGES).getRecords().size());
            assertEquals(1, data.store(SEQUENCE).getRecords().size());
        }
    }

    @Test
    public void anUncertainConfirmationCannotBeSubmittedAgain() throws Exception {
        final Configuration config = configuration();
        try (BoardData actual = BoardData.open(config.storage().database())) {
            final var uncertain = new RecoveryRequiredException("Simulated lost commit result", null);
            final var count = new java.util.concurrent.atomic.AtomicInteger();
            // The real store commits and then the test double loses the acknowledgement.
            final var noAcknowledgement = new com.kniazkov.widgets.db.Database() {
                @Override
                public com.kniazkov.widgets.db.Store getStore(String name) {
                    return actual.store(name);
                }

                @Override
                public java.util.List<com.kniazkov.widgets.db.DataRecord> commit(
                        java.util.List<? extends com.kniazkov.widgets.db.Draft> drafts,
                        java.util.List<? extends com.kniazkov.widgets.db.DataRecord> removals, Runnable validation) {
                    count.incrementAndGet();
                    actual.database().commit(drafts, removals, validation);
                    throw uncertain;
                }

                @Override
                public void close() { }
            };
            final BoardData data = new BoardData(noAcknowledgement);
            final var publication = new ThreadPublication(config, data, new Moderation(data, config.moderatorIp()));
            final var form = publication.prepare(peer("192.0.2.5"), "b");
            final var image = publication.images().store(upload());
            assertSame(uncertain, assertThrows(RecoveryRequiredException.class,
                    () -> form.publish("abc", "body", List.of(image))));
            assertSame(uncertain, assertThrows(RecoveryRequiredException.class,
                    () -> form.publish("abc", "body", List.of(image))));
            assertEquals(1, count.get());
        }
        try (BoardData data = BoardData.open(config.storage().database())) {
            assertEquals(1, data.store(THREADS).getRecords().size());
            assertEquals(1, data.store(MESSAGES).getRecords().size());
        }
    }

    private static void assertEmpty(BoardData data) {
        for (String store : List.of(THREADS, MESSAGES, SEQUENCE)) {
            assertTrue(data.store(store).getRecords().isEmpty());
        }
    }

    private Configuration configuration() throws IOException {
        final Path config = temporary.getRoot().toPath().resolve("app.json");
        final String defaults = Files.readString(Path.of("imageboard.json"));
        final String tech = """
                {"code":"tech","title":"Техника","description":"Другое","capacity":20,"bumpLimit":0}
                """;
        Files.writeString(config, defaults.replace("100,\n    \"maxMessageChars\": 5000", "3,\n    \"maxMessageChars\": 4")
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
