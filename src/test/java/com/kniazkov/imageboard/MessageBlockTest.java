/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.view.Markdown;
import com.kniazkov.widgets.view.Panel;
import com.kniazkov.widgets.view.Stack;
import com.kniazkov.widgets.view.Button;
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
import javax.imageio.ImageIO;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public final class MessageBlockTest {
    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void buildsOnlyExistingColumnsAndPreservesTheHiddenMessageNumber() throws Exception {
        final Path directory = temporary.getRoot().toPath();
        final Path configPath = directory.resolve("app.json");
        Files.copy(Path.of("imageboard.json"), configPath);
        final var config = Configuration.load(configPath);
        final var reader = peer("127.0.0.2");
        final var admin = peer("127.0.0.1");
        try (BoardData data = BoardData.open(config.storage().database())) {
            final var moderator = new Moderation(data, config.moderatorIp());
            final var posting = new ThreadPublication(config, data, moderator);
            final var visible = new Visibility(data, moderator);
            try (var references = new MessageReferences(data, moderator)) {
                final Path file = directory.resolve("image.png");
                ImageIO.write(new BufferedImage(12, 8, BufferedImage.TYPE_INT_ARGB), "png", file.toFile());
                final var image = posting.images().store(file);
                final var topic = posting.prepare(reader, "b").publish("Topic", "Both", List.of(image));
                posting.prepareReply(reader, topic.threadId()).publish("Text only", List.of());
                posting.prepareReply(reader, topic.threadId()).publish("", List.of(image));
                final var rows = data.messages(topic.threadId()).getRecords();
                final var ordinary = rows.stream().map(row -> visible.visibleMessage(reader, row.getId()).orElseThrow())
                        .map(MessageBlock.State::new).toList();
                final var operator = new MessageBlock.State(visible.visibleMessage(admin, rows.getFirst().getId()).orElseThrow());
                final var ru = ResourceBundle.getBundle("imageboard", Locale.forLanguageTag("ru"));
                final var en = ResourceBundle.getBundle("imageboard", Locale.ENGLISH);
                final var both = new MessageBlock(ordinary.getFirst(), ru, references, reader, Runnable::run);
                final var text = new MessageBlock(ordinary.get(1), ru, references, reader, Runnable::run);
                final var attachment = new MessageBlock(ordinary.get(2), en, references, reader, Runnable::run);
                final var adminBlock = new MessageBlock(operator, en, references, admin, Runnable::run);
                try {
                    assertEquals("№1", header(both));
                    assertEquals("№1 · IP: 127.0.0.2", header(adminBlock));
                    final var layout = (Stack) content(both).getChild(0);
                    assertEquals(2, layout.getChildCount());
                    final var thumb = (Panel) layout.getChild(0);
                    final var imageButton = (Button) ((Section) thumb.getChild(0)).getChild(0);
                    assertEquals(144, imageButton.getWidth().getPixels());
                    assertEquals(108, imageButton.getHeight().getPixels());
                    assertTrue(((Panel) layout.getChild(1)).getChild(0) instanceof Markdown);
                    assertTrue(content(text).getChild(0) instanceof Markdown);
                    assertTrue(content(attachment).getChild(0) instanceof Section);
                    assertEquals(1, content(attachment).getChildCount());

                    final var originalLayout = content(adminBlock).getChild(0);
                    moderator.setMessageHidden(admin, rows.getFirst().getId(), true);
                    ordinary.getFirst().setData(new Visibility.HiddenMessage(1));
                    operator.setData(visible.visibleMessage(admin, rows.getFirst().getId()).orElseThrow());
                    assertEquals("№1 · Сообщение скрыто", header(both));
                    assertEquals(0, content(both).getChildCount());
                    assertEquals("№1 · IP: 127.0.0.2 · Message hidden", header(adminBlock));
                    assertSame(originalLayout, content(adminBlock).getChild(0));
                    assertThrows(IllegalArgumentException.class, () -> ordinary.getFirst().setData(new Visibility.HiddenMessage(2)));
                } finally {
                    both.dispose();
                    text.dispose();
                    attachment.dispose();
                    adminBlock.dispose();
                }
            }
        }
    }

    private static String header(MessageBlock widget) {
        return ((TextWidget) ((Section) widget.getChild(0)).getChild(0)).getText();
    }

    private static Panel content(MessageBlock widget) {
        return (Panel) widget.getChild(1);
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
}
