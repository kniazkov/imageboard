/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.view.Markdown;
import java.awt.image.BufferedImage;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import javax.imageio.ImageIO;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public final class MessageReferencesTest {
    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void resolvesOnlyTextReferencesAndKeepsWidgetsFormatting() {
        final String input = """
                >>1 text >>2 and >>999
                > green >>2
                **bold** *em* ~~del~~ __under__ ||secret|| <b>literal</b>
                \\>>12 `>>13` ``inline ` >>14`` [>>15](https://example.org)
                > ```java
                > >>16
                > ```
                ~~~
                >>17
                ~~~
                https://example.org/docs?q=1, and [named](https://example.org/somewhere).
                """;
        final var parsed = MessageMarkup.parse(input);
        assertEquals(Set.of(1, 2, 999), parsed.targets());
        final String result = parsed.render(n -> n == 999 ? null : "/_thread?message=" + n);
        assertTrue(result.startsWith("[>>1](/_thread?message=1) text [>>2](/_thread?message=2) and >>999\n"));
        assertTrue(result.contains("> green [>>2](/_thread?message=2)"));
        assertTrue(result.contains("**bold** *em* ~~del~~ __under__ ||secret|| <b>literal</b>"));
        assertTrue(result.contains("\\>>12 `>>13` ``inline ` >>14`` [>>15](https://example.org)"));
        assertTrue(result.contains("> >>16"));
        assertTrue(result.contains("~~~\n>>17\n~~~"));
        assertTrue(result.contains("[https://example.org/docs?q=1](https://example.org/docs?q=1),"));
        assertTrue(result.contains("[named](https://example.org/somewhere)"));
        assertEquals(Markdown.Mode.SHORT_MESSAGE, MessageMarkup.widget(result).getMode());
    }

    @Test
    public void linksAcrossBoardsAndBacklinksFollowRolesAndRestart() throws Exception {
        final var cfg = configuration();
        final var guest = context("127.0.0.2");
        final var admin = context("127.0.0.1");
        final var queue = new ConcurrentLinkedQueue<Runnable>();
        try (BoardData data = BoardData.open(cfg.storage().database())) {
            final var policy = new Moderation(data, cfg.moderatorIp());
            final var publication = new ThreadPublication(cfg, data, policy);
            try (var references = new MessageReferences(data, policy);
                 var firstLive = references.open(guest, 1, queue::add);
                 var secondLive = references.open(guest, 1, queue::add);
                 var adminLive = references.open(admin, 1, queue::add)) {
                final var image = publication.images().store(upload());
                final var a = publication.prepare(guest, "b").publish("First thread", "First post", List.of(image));
                final var b = publication.prepare(guest, "tech").publish("Other thread", "Other post", List.of(image));
                drain(queue);
                final var firstPush = new ArrayList<Optional<MessageReferences.Display>>();
                final var secondPush = new ArrayList<Optional<MessageReferences.Display>>();
                firstLive.addListener(firstPush::add);
                secondLive.addListener(secondPush::add);
                final var source = publication.prepareReply(guest, b.threadId())
                        .publish(">>1 and >>1 and >>2 and >>999 with `>>3`", List.of());
                drain(queue);
                assertEquals(1, firstPush.size());
                assertEquals(firstPush, secondPush);
                final var back = new MessageReferences.Link(3, MessageReferences.threadAddress("tech", b.threadId(), 3));
                assertEquals(List.of(back), firstLive.getData().orElseThrow().incoming());
                final var third = references.display(guest, source.number()).orElseThrow();
                assertEquals(2, third.markdown().split("\\(/_thread\\?board=b", -1).length - 1);
                assertTrue(third.markdown().contains(MessageReferences.threadAddress("b", a.threadId(), 1)));
                assertTrue(third.markdown().contains(MessageReferences.threadAddress("tech", b.threadId(), 2)));
                assertTrue(third.markdown().contains("and >>999 with `>>3`"));
                assertTrue(third.incoming().isEmpty());

                final var thirdId = data.messages(b.threadId()).getRecords().getLast().getId();
                policy.setMessageHidden(admin, thirdId, true);
                drain(queue);
                assertTrue(firstLive.getData().orElseThrow().incoming().isEmpty());
                assertTrue(references.display(guest, 3).isEmpty());
                assertEquals(List.of(back), adminLive.getData().orElseThrow().incoming());
                policy.setMessageHidden(admin, thirdId, false);
                drain(queue);
                assertEquals(List.of(back), firstLive.getData().orElseThrow().incoming());
                policy.setThreadHidden(admin, b.threadId(), true);
                drain(queue);
                assertTrue(firstLive.getData().orElseThrow().incoming().isEmpty());
                assertTrue(references.display(guest, 3).isEmpty());
                assertEquals(List.of(back), adminLive.getData().orElseThrow().incoming());
                policy.setThreadHidden(admin, b.threadId(), false);
                policy.setThreadHidden(admin, a.threadId(), true);
                drain(queue);
                assertTrue(firstLive.getData().isEmpty());
                assertTrue(references.display(guest, 3).orElseThrow().markdown().startsWith(">>1 and >>1 and"));
                assertTrue(references.display(admin, 3).orElseThrow().markdown().startsWith("[>>1]"));
                policy.setThreadHidden(admin, a.threadId(), false);
                drain(queue);
                assertEquals(List.of(back), firstLive.getData().orElseThrow().incoming());
                assertEquals(firstPush, secondPush);
                firstLive.close();
                final int count = firstPush.size();
                policy.setMessageHidden(admin, thirdId, true);
                drain(queue);
                assertEquals(count, firstPush.size());
                assertEquals(count + 1, secondPush.size());
                policy.setMessageHidden(admin, thirdId, false);
                drain(queue);
            }
        }
        try (BoardData data = BoardData.open(cfg.storage().database());
             var references = new MessageReferences(data, new Moderation(data, cfg.moderatorIp()))) {
            final var incoming = references.display(guest, 1).orElseThrow().incoming();
            assertEquals(1, incoming.size());
            assertEquals(3, incoming.getFirst().number());
            assertEquals(1, references.display(guest, 2).orElseThrow().incoming().size());
        }
    }

    private Configuration configuration() throws Exception {
        final Path path = temporary.getRoot().toPath().resolve("app.json");
        final String defaults = Files.readString(Path.of("imageboard.json"));
        final String other = """
                {"code":"tech","title":"Техника","description":"Другое","capacity":3,"bumpLimit":0}
                """;
        Files.writeString(path, defaults.replace("\n  ]", "," + other + "\n  ]"));
        return Configuration.load(path);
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

    private static void drain(ConcurrentLinkedQueue<Runnable> tasks) {
        for (Runnable work; (work = tasks.poll()) != null;) {
            work.run();
        }
    }
}
