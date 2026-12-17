/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.PageContext;
import java.awt.image.BufferedImage;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static com.kniazkov.imageboard.BoardData.*;
import static org.junit.Assert.*;

public final class VisibilityTest {
    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void liveReadersAndModeratorSeeOnlyTheirProjectionAndIndependentHiddenFlags() throws Exception {
        final Configuration config = configuration();
        final PageContext admin = context("127.0.0.1");
        final PageContext guest = context("192.0.2.3");
        final Queue<Runnable> updates = new ArrayDeque<>();
        UUID id;
        UUID replyId;
        try (BoardData data = BoardData.open(config.storage().database())) {
            final var policy = new Moderation(data, config.moderatorIp());
            final var service = new ThreadPublication(config, data, policy);
            final var visibility = new Visibility(data, policy);
            final var image = service.images().store(upload());
            id = service.prepare(guest, "b").publish("Synthetic topic", "First post", List.of(image)).threadId();
            service.prepareReply(guest, id).publish("Synthetic reply", List.of(image));
            replyId = data.messages(id).getRecords().getLast().getId();
            final UUID first = data.messages(id).getRecords().getFirst().getId();
            try (var board = visibility.openBoard(guest, "b", updates::add);
                 var adminBoard = visibility.openBoard(admin, "b", updates::add);
                 var reader = visibility.openThread(guest, "b", id, updates::add);
                 var moderator = visibility.openThread(admin, "b", id, updates::add);
                 var wrongBoard = visibility.openThread(guest, "wrong", id, updates::add)) {
                assertSame(Visibility.Unavailable.MISSING, wrongBoard.getData());
                assertEquals(1, board.getData().size());
                assertFalse(reader.setData(Visibility.Unavailable.HIDDEN));
                assertTrue(visibility.visibleMessage(guest, replyId).orElseThrow().authorIp().isEmpty());
                assertEquals("192.0.2.3", visibility.visibleMessage(admin, replyId).orElseThrow().authorIp().orElseThrow());
                final var updateCount = new AtomicInteger();
                reader.addListener(view -> updateCount.incrementAndGet());
                final UUID thread = id;
                final UUID reply = replyId;
                assertThrows(SecurityException.class, () -> policy.setThreadHidden(guest, thread, true));
                assertThrows(SecurityException.class, () -> policy.setMessageHidden(guest, reply, true));

                policy.setMessageHidden(admin, replyId, true);
                final long revision = data.store(MESSAGES).getRecord(replyId).getRevision();
                policy.setMessageHidden(admin, replyId, true);
                assertEquals(revision, data.store(MESSAGES).getRecord(replyId).getRevision());
                assertThrows(SecurityException.class, () -> policy.setMessageHidden(guest, reply, true));
                assertTrue(visibility.visibleMessage(guest, replyId).isEmpty());
                drain(updates);
                final var read = (Visibility.VisibleThread) reader.getData();
                assertEquals(new Visibility.HiddenMessage(2), read.messages().getLast());
                final var adminView = (Visibility.VisibleThread) moderator.getData();
                assertEquals("Synthetic reply", ((Visibility.VisibleMessage) adminView.messages().getLast()).body());
                assertTrue(((Visibility.VisibleMessage) adminView.messages().getLast()).hidden());
                assertEquals(1, updateCount.get());

                policy.setThreadHidden(admin, id, true);
                assertTrue(visibility.visibleMessage(guest, first).isEmpty());
                assertEquals("First post", visibility.visibleMessage(admin, first).orElseThrow().body());
                drain(updates);
                assertSame(Visibility.Unavailable.HIDDEN, reader.getData());
                assertTrue(board.getData().isEmpty());
                assertTrue(adminBoard.getData().getFirst().hidden());
                assertTrue(((Visibility.VisibleThread) moderator.getData()).summary().hidden());

                policy.setThreadHidden(admin, id, false);
                drain(updates);
                assertEquals(1, board.getData().size());
                assertEquals(new Visibility.HiddenMessage(2), ((Visibility.VisibleThread) reader.getData()).messages().getLast());
                assertEquals(1, data.store(THREADS).getRecord(id).model(REPLIES).getData().intValue());
                assertEquals(2, data.store(THREADS).getRecord(id).model(BUMP_KEY).getData().intValue());
                assertEquals(3, updateCount.get());

                // While a page update is queued, a later hide supersedes the older visible snapshot.
                policy.setMessageHidden(admin, replyId, false);
                policy.setThreadHidden(admin, id, true);
                drain(updates);
                assertSame(Visibility.Unavailable.HIDDEN, reader.getData());
                assertEquals(4, updateCount.get());
                policy.setMessageHidden(admin, replyId, true);
                reader.close();
                policy.setThreadHidden(admin, id, false);
                drain(updates);
                assertEquals(4, updateCount.get());
                policy.setThreadHidden(admin, id, true);
                drain(updates);
            }
        }
        try (BoardData data = BoardData.open(config.storage().database())) {
            final var policy = new Moderation(data, config.moderatorIp());
            final var visibility = new Visibility(data, policy);
            try (var direct = visibility.openThread(guest, "b", id, updates::add)) {
                assertSame(Visibility.Unavailable.HIDDEN, direct.getData());
                assertTrue(visibility.visibleMessage(guest, replyId).isEmpty());
                assertTrue(visibility.visibleMessage(admin, replyId).orElseThrow().hidden());
                policy.setThreadHidden(admin, id, false);
                drain(updates);
                assertEquals(new Visibility.HiddenMessage(2), ((Visibility.VisibleThread) direct.getData()).messages().getLast());
                policy.setMessageHidden(admin, replyId, false);
                drain(updates);
                final var restored = (Visibility.VisibleMessage) ((Visibility.VisibleThread) direct.getData()).messages().getLast();
                assertEquals("Synthetic reply", restored.body());
                assertFalse(restored.image().isEmpty());
                assertFalse(restored.thumbnail().isEmpty());
                assertTrue(restored.authorIp().isEmpty());
            }
        }
    }

    private Configuration configuration() throws Exception {
        final Path config = temporary.getRoot().toPath().resolve("app.json");
        Files.copy(Path.of("imageboard.json"), config);
        return Configuration.load(config);
    }

    private Path upload() throws Exception {
        final Path path = temporary.getRoot().toPath().resolve("fixture.png");
        ImageIO.write(new BufferedImage(12, 8, BufferedImage.TYPE_INT_ARGB), "png", path.toFile());
        return path;
    }

    private static PageContext context(String ip) throws Exception {
        final InetAddress address = InetAddress.getByName(ip);
        return new PageContext() {
            @Override
            public Optional<InetAddress> getRemoteAddress() {
                return Optional.of(address);
            }
        };
    }

    private static void drain(Queue<Runnable> pending) {
        for (Runnable next; (next = pending.poll()) != null;) {
            next.run();
        }
    }
}
