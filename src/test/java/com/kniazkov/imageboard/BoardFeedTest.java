/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.PageContext;
import java.awt.image.BufferedImage;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import javax.imageio.ImageIO;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public final class BoardFeedTest {
    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void liveBoardAppliesRoleBeforeCapacityAndKeepsDirectAccessIndependent() throws Exception {
        final Configuration config = configuration();
        final PageContext reader = peer("192.0.2.3");
        final PageContext admin = peer("127.0.0.1");
        final var pending = new ConcurrentLinkedQueue<Runnable>();
        try (BoardData data = BoardData.open(config.storage().database())) {
            final var policy = new Moderation(data, config.moderatorIp());
            final var service = new ThreadPublication(config, data, policy);
            final var visibility = new Visibility(data, policy);
            final var image = service.images().store(upload());
            final var bSettings = config.boards().getFirst();
            final var tech = config.boards().getLast();
            final UUID a = create(service, reader, "b", "A", image);
            final UUID b = create(service, reader, "b", "B", image);
            final UUID c = create(service, reader, "b", "C", image);
            final UUID t = create(service, reader, "tech", "Technology", image);
            try (var viewport = visibility.openBoardFeed(reader, bSettings, 1, pending::add);
                 var first = visibility.openBoardFeed(reader, bSettings, 2, pending::add);
                 var second = visibility.openBoardFeed(reader, bSettings, 2, pending::add);
                 var moderator = visibility.openBoardFeed(admin, bSettings, 2, pending::add);
                 var other = visibility.openBoardFeed(reader, tech, 2, pending::add);
                 var direct = visibility.openThread(reader, "b", a, pending::add)) {
                assertEquals(List.of(c), ids(viewport.getData()));
                assertTrue(viewport.getData().hasMore());
                assertEquals(2, viewport.getData().total());
                assertEquals(List.of(c, b), ids(first.getData()));
                assertFalse(first.getData().hasMore());
                assertTrue(direct.getData() instanceof Visibility.VisibleThread);
                final var firstUpdates = new ArrayList<Visibility.BoardPage>();
                final var secondUpdates = new ArrayList<Visibility.BoardPage>();
                final var crossBoard = new ArrayList<Visibility.BoardPage>();
                first.addListener(firstUpdates::add);
                second.addListener(secondUpdates::add);
                other.addListener(crossBoard::add);

                final int moved = service.prepareReply(reader, a).publish("bumps A", List.of()).number();
                drain(pending);
                assertEquals(List.of(a, c), ids(first.getData()));
                assertEquals(first.getData(), second.getData());
                assertEquals(1, firstUpdates.size());
                assertEquals(firstUpdates, secondUpdates);
                assertEquals(moved, first.getData().threads().getFirst().replies().getFirst().number());
                assertEquals(List.of(t), ids(other.getData()));
                assertTrue(crossBoard.isEmpty());

                policy.setThreadHidden(admin, a, true);
                drain(pending);
                assertEquals(List.of(c, b), ids(first.getData()));
                assertEquals(List.of(a, c), ids(moderator.getData()));
                assertTrue(moderator.getData().threads().getFirst().thread().hidden());
                assertSame(Visibility.Unavailable.HIDDEN, direct.getData());

                policy.setThreadHidden(admin, a, false);
                drain(pending);
                assertEquals(List.of(a, c), ids(first.getData()));
                // Hit the limit, then create a newer topic. Further replies change only the preview.
                final UUID d = create(service, reader, "b", "D", image);
                drain(pending);
                final int reply = service.prepareReply(reader, a).publish("preview only", List.of()).number();
                drain(pending);
                assertEquals(List.of(d, a), ids(first.getData()));
                assertEquals(reply, first.getData().threads().getLast().replies().getLast().number());
                assertEquals(firstUpdates, secondUpdates);
                first.close();
                final int delivered = firstUpdates.size();
                service.prepareReply(reader, a).publish("remaining subscriber", List.of());
                drain(pending);
                assertEquals(delivered, firstUpdates.size());
                assertEquals(delivered + 1, secondUpdates.size());
                assertTrue(crossBoard.isEmpty());
            }
        }
    }

    @Test
    public void keepsFirstPostAndThreeLatestReplySlotsIncludingHiddenNumbers() throws Exception {
        final Configuration config = configuration();
        final PageContext reader = peer("192.0.2.4");
        final PageContext admin = peer("127.0.0.1");
        final var pending = new ConcurrentLinkedQueue<Runnable>();
        try (BoardData data = BoardData.open(config.storage().database())) {
            final var policy = new Moderation(data, config.moderatorIp());
            final var service = new ThreadPublication(config, data, policy);
            final var visibility = new Visibility(data, policy);
            final UUID id = create(service, reader, "b", "A", service.images().store(upload()));
            try (var publicFeed = visibility.openBoardFeed(reader, config.boards().getFirst(), 2, pending::add);
                 var modFeed = visibility.openBoardFeed(admin, config.boards().getFirst(), 2, pending::add)) {
                for (int n = 0; n <= 8; n++) {
                    if (n > 0) {
                        service.prepareReply(reader, id).publish("Reply " + n, List.of());
                        drain(pending);
                    }
                    final var view = publicFeed.getData().threads().getFirst();
                    assertEquals(1, view.first().number());
                    assertEquals(Math.max(0, n - 3), view.omitted());
                    assertEquals(java.util.stream.IntStream.rangeClosed(Math.max(2, n - 1), n + 1).boxed().toList(),
                            view.replies().stream().map(Visibility.MessageView::number).toList());
                }
                final UUID last = data.messages(id).getRecords().getLast().getId();
                policy.setMessageHidden(admin, last, true);
                drain(pending);
                final var read = publicFeed.getData().threads().getFirst();
                assertEquals(5, read.omitted());
                assertEquals(new Visibility.HiddenMessage(9), read.replies().getLast());
                final var mod = modFeed.getData().threads().getFirst();
                assertEquals("Reply 8", ((Visibility.VisibleMessage) mod.replies().getLast()).body());
                policy.setMessageHidden(admin, last, false);
                drain(pending);
                assertEquals("Reply 8", ((Visibility.VisibleMessage) publicFeed.getData().threads().getFirst()
                        .replies().getLast()).body());
            }
        }
    }

    private static UUID create(ThreadPublication service, PageContext peer, String board, String title,
                               AttachmentImages.Copies image) throws Exception {
        return service.prepare(peer, board).publish(title, "First message", List.of(image)).threadId();
    }

    private static List<UUID> ids(Visibility.BoardPage page) {
        return page.threads().stream().map(view -> view.thread().id()).toList();
    }

    private Configuration configuration() throws Exception {
        final Path path = temporary.getRoot().toPath().resolve("app.json");
        final String defaults = Files.readString(Path.of("imageboard.json"));
        final String second = """
                {"code":"tech","title":"Техника","description":"Другое","capacity":3,"bumpLimit":0}
                """;
        Files.writeString(path, defaults.replace("\"capacity\": 100", "\"capacity\": 2")
                .replace("\"bumpLimit\": 500", "\"bumpLimit\": 1")
                .replace("\n  ]", "," + second + "\n  ]"));
        return Configuration.load(path);
    }

    private Path upload() throws Exception {
        final Path path = temporary.getRoot().toPath().resolve("fixture.png");
        ImageIO.write(new BufferedImage(12, 8, BufferedImage.TYPE_INT_ARGB), "png", path.toFile());
        return path;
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

    private static void drain(ConcurrentLinkedQueue<Runnable> tasks) {
        for (Runnable work; (work = tasks.poll()) != null;) {
            work.run();
        }
    }
}
