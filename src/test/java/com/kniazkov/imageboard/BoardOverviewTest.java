/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.view.Link;
import com.kniazkov.widgets.view.Panel;
import com.kniazkov.widgets.view.Section;
import com.kniazkov.widgets.view.TextWidget;
import java.awt.image.BufferedImage;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import javax.imageio.ImageIO;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public final class BoardOverviewTest {
    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void expandsOnlyOneBoardViewportAndMovesItsExistingCards() throws Exception {
        final Path path = temporary.getRoot().toPath();
        final Path json = path.resolve("app.json");
        Files.writeString(json, Files.readString(Path.of("imageboard.json")).replace("\"capacity\": 100", "\"capacity\": 23"));
        final var config = Configuration.load(json);
        final var board = config.boards().getFirst();
        final var peer = reader();
        try (BoardData data = BoardData.open(config.storage().database());
             var updates = Executors.newSingleThreadExecutor()) {
            final var policy = new Moderation(data, config.moderatorIp());
            final var publishing = new ThreadPublication(config, data, policy);
            final var visibility = new Visibility(data, policy);
            try (var references = new MessageReferences(data, policy)) {
                final Path file = path.resolve("fixture.png");
                ImageIO.write(new BufferedImage(12, 8, BufferedImage.TYPE_INT_ARGB), "png", file.toFile());
                final var image = publishing.images().store(file);
                ThreadPublication.Published first = null;
                ThreadPublication.Published last = null;
                for (int i = 1; i <= 23; i++) {
                    last = publishing.prepare(peer, "b").publish("Topic " + i, "Opening", List.of(image));
                    if (first == null) {
                        first = last;
                    }
                }
                final var ru = create(visibility, references, board, peer, "ru", updates::execute);
                final var en = create(visibility, references, board, peer, "en", updates::execute);
                try {
                    assertEquals(10, cards(ru).getChildCount());
                    assertEquals(10, cards(en).getChildCount());
                    final var recent = (Panel) cards(ru).getChild(0);
                    ru.showMore();
                    assertEquals(20, cards(ru).getChildCount());
                    ru.showMore();
                    assertEquals(23, cards(ru).getChildCount());
                    assertSame(recent, cards(ru).getChild(0));
                    assertTrue(((Section) ru.getChild(1)).isHidden());
                    assertEquals(10, cards(en).getChildCount());
                    final var older = cards(ru).getChild(22);

                    publishing.prepareReply(peer, first.threadId()).publish("Older moves", List.of());
                    updates.submit(() -> {}).get(5, TimeUnit.SECONDS);
                    assertSame(older, cards(ru).getChild(0));
                    assertSame(recent, cards(ru).getChild(1));
                    assertEquals("Topic 1", link((Panel) cards(en).getChild(0)).getText());
                    assertEquals(MessageReferences.threadAddress("b", first.threadId(), first.number()),
                            link((Panel) cards(en).getChild(0)).getHref());
                    for (int i = 1; i <= 5; i++) {
                        publishing.prepareReply(peer, last.threadId()).publish("Reply " + i, List.of());
                        updates.submit(() -> {}).get(5, TimeUnit.SECONDS);
                        final var latestRu = (Panel) cards(ru).getChild(0);
                        final var latestEn = (Panel) cards(en).getChild(0);
                        if (i <= 3) {
                            assertTrue(((Section) latestRu.getChild(2)).isHidden());
                        } else {
                            assertEquals(i == 4 ? "Пропущено 1 сообщение" : "Пропущено 2 сообщения", omitted(latestRu));
                            assertEquals(i == 4 ? "1 message omitted" : "2 messages omitted", omitted(latestEn));
                            assertEquals(3, ((Panel) latestRu.getChild(3)).getChildCount());
                        }
                    }
                } finally {
                    ru.dispose();
                    en.dispose();
                }
            }
        }
    }

    private static BoardOverview create(Visibility visibility, MessageReferences references, BoardConfiguration board,
                                        PageContext peer, String language, java.util.function.Consumer<Runnable> update) {
        return new BoardOverview(visibility, references, board, peer,
                ResourceBundle.getBundle("imageboard", Locale.forLanguageTag(language)), 10, update);
    }

    private static Panel cards(BoardOverview view) {
        return (Panel) view.getChild(0);
    }

    private static Link link(Panel card) {
        return (Link) ((Section) card.getChild(0)).getChild(0);
    }

    private static String omitted(Panel card) {
        return ((TextWidget) ((Section) card.getChild(2)).getChild(0)).getText();
    }

    private static PageContext reader() throws Exception {
        final InetAddress ip = InetAddress.getByName("127.0.0.2");
        return new PageContext() {
            @Override
            public Optional<InetAddress> getRemoteAddress() {
                return Optional.of(ip);
            }
        };
    }
}
