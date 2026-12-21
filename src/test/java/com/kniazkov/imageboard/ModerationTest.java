/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.db.Draft;
import java.net.InetAddress;
import java.net.Inet6Address;
import java.nio.file.Path;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public final class ModerationTest {
    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void trustsOnlyTheDirectPeerAndAssignsAuthorFromIt() throws Exception {
        final InetAddress moderator = InetAddress.getByName("192.0.2.1");
        final InetAddress reader = InetAddress.getByName("192.0.2.2");
        final PageContext unrelated = context(reader);
        unrelated.parameters = Map.of("moderatorIp", "192.0.2.1", "role", "moderator");
        try (BoardData data = BoardData.open(path())) {
            final Moderation policy = new Moderation(data, moderator);
            assertTrue(policy.isModerator(context(moderator)));
            final byte[] mapped = new byte[16];
            mapped[10] = mapped[11] = (byte) 255;
            System.arraycopy(moderator.getAddress(), 0, mapped, 12, 4);
            assertTrue(policy.isModerator(context(Inet6Address.getByAddress(null, mapped, 0))));
            assertFalse(policy.isModerator(unrelated));
            assertFalse(policy.isModerator(new PageContext()));
            final Draft message = post(data, "b");
            assertThrows(SecurityException.class,
                    () -> policy.commitPublication(new PageContext(), message, List.of()));
            assertTrue(data.store(BoardData.MESSAGES).getRecords().isEmpty());
            final var record = policy.commitPublication(unrelated, message, List.of()).getFirst();
            assertEquals("192.0.2.2", record.model(BoardData.IP).getData());
            assertThrows(SecurityException.class, () -> policy.setBlocked(unrelated, record.getId(), true));
        }
    }

    @Test
    public void openFormsAndWritesTrackGlobalDurableBlocks() throws Exception {
        final InetAddress moderator = InetAddress.getByName("192.0.2.1");
        final InetAddress reader = InetAddress.getByName("2001:db8::2");
        final PageContext peer = context(reader);
        final PageContext administrator = context(moderator);
        final Queue<Runnable> updates = new ConcurrentLinkedQueue<>();
        UUID original;
        try (BoardData data = BoardData.open(path())) {
            final Moderation policy = new Moderation(data, moderator);
            // Seed an existing message with a different spelling of the same IPv6 literal.
            final Draft seed = post(data, "b");
            seed.model(BoardData.IP).setData("2001:db8::2");
            original = seed.commit().getId();
            assertThrows(SecurityException.class, () -> policy.openAuthor(peer, original, updates::add));
            try (var first = policy.open(peer, updates::add);
                 var second = policy.open(peer, updates::add);
                 var author = policy.openAuthor(administrator, original, updates::add)) {
                drain(updates);
                assertTrue(first.getData());
                assertTrue(second.getData());
                assertTrue(author.getData());
                policy.setBlocked(administrator, original, true);
                policy.setBlocked(administrator, original, true);
                assertEquals(1, data.store(BoardData.BLOCKS).getRecords().size());
                final Draft anotherBoard = post(data, "tech");
                // Even before the UI processes its queued update, the write must fail.
                assertTrue(first.getData());
                final Draft related = data.store(BoardData.SEQUENCE).createDraft();
                related.model(BoardData.LAST_NUMBER).setData(2);
                assertThrows(SecurityException.class,
                        () -> policy.commitPublication(peer, anotherBoard, List.of(related)));
                assertTrue(data.store(BoardData.SEQUENCE).getRecords().isEmpty());
                drain(updates);
                assertFalse(first.getData());
                assertFalse(second.getData());
                assertFalse(author.getData());
                assertFalse(first.setData(true));
                assertEquals(original, data.store(BoardData.MESSAGES).getRecords().getFirst().getId());
            }
        }
        try (BoardData data = BoardData.open(path())) {
            final Moderation policy = new Moderation(data, moderator);
            try (var reopened = policy.open(peer, updates::add)) {
                drain(updates);
                assertFalse(reopened.getData());
                final Draft reply = post(data, "tech");
                assertThrows(SecurityException.class, () -> policy.commitPublication(peer, reply, List.of()));
                policy.setBlocked(administrator, original, false);
                policy.setBlocked(administrator, original, false);
                drain(updates);
                assertTrue(reopened.getData());
                policy.commitPublication(peer, reply, List.of());
                assertEquals(2, data.store(BoardData.MESSAGES).getRecords().size());
            }
        }
    }

    private static void drain(Queue<Runnable> queue) {
        for (Runnable next; (next = queue.poll()) != null;) {
            next.run();
        }
    }

    private Path path() {
        return temporary.getRoot().toPath().resolve("test.sqlite");
    }

    private static Draft post(BoardData data, String board) {
        final Draft thread = data.store(BoardData.THREADS).createDraft();
        thread.model(BoardData.BOARD).setData(board);
        final Draft message = data.store(BoardData.MESSAGES).createDraft();
        message.model(BoardData.THREAD).setData(thread.commit().getId());
        return message;
    }

    private static PageContext context(InetAddress address) {
        return new PageContext() {
            @Override
            public Optional<InetAddress> getRemoteAddress() {
                return Optional.of(address);
            }
        };
    }
}
