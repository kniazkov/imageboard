/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.view.Panel;
import com.kniazkov.widgets.view.RootWidget;
import com.kniazkov.widgets.view.Section;
import com.kniazkov.widgets.view.TextWidget;
import java.awt.image.BufferedImage;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public final class ThreadPageTest {
    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void retainsExistingWidgetsAndReopensHiddenOrDisplacedDirectThreads() throws Exception {
        final Path directory = temporary.getRoot().toPath();
        final Path configPath = directory.resolve("app.json");
        Files.writeString(configPath, Files.readString(Path.of("imageboard.json")).replace("\"capacity\": 100", "\"capacity\": 1"));
        final var config = Configuration.load(configPath);
        try (BoardData data = BoardData.open(config.storage().database());
             var updates = Executors.newSingleThreadExecutor();
             var uploads = Executors.newSingleThreadScheduledExecutor()) {
            final var policy = new Moderation(data, config.moderatorIp());
            final var service = new ThreadPublication(config, data, policy);
            final var visibility = new Visibility(data, policy);
            final var visitor = peer("127.0.0.2");
            final var admin = peer("127.0.0.1");
            final Path file = directory.resolve("fixture.png");
            ImageIO.write(new BufferedImage(12, 8, BufferedImage.TYPE_INT_ARGB), "png", file.toFile());
            final var image = service.images().store(file);
            final UUID id = service.prepare(visitor, "b").publish("Original", "First", List.of(image)).threadId();
            service.prepare(visitor, "b").publish("More recent", "Other", List.of(image));
            visitor.parameters = admin.parameters = Map.of("board", "b", "thread", id.toString());
            try (var references = new MessageReferences(data, policy)) {
                final var texts = ResourceBundle.getBundle("imageboard", Locale.ENGLISH);
                final var page = new ThreadPage(config, texts, visibility, references, updates, service, policy,
                        (context, schedule) -> new AttachmentField(service.images(), policy, context, texts,
                                config.images().maxUploadBytes(), uploads, schedule));
                final var reader = new RootWidget();
                final var moderator = new RootWidget();
                final var replacement = new RootWidget();
                try {
                    page.create(reader, visitor);
                    page.create(moderator, admin);
                    assertEquals("Original", title(reader));
                    final var first = panel(reader, 1).getChild(0);
                    final var form = panel(reader, 3).getChild(0);
                    assertTrue(form instanceof ReplyForm);
                    service.prepareReply(visitor, id).publish("Reply 1", List.of());
                    await(updates);
                    final var reply = panel(reader, 2).getChild(0);
                    service.prepareReply(visitor, id).publish("Reply 2", List.of());
                    await(updates);
                    assertSame(first, panel(reader, 1).getChild(0));
                    assertSame(form, panel(reader, 3).getChild(0));
                    assertSame(reply, panel(reader, 2).getChild(0));
                    assertEquals(2, panel(reader, 2).getChildCount());
                    assertEquals(2, panel(moderator, 3).getChildCount());
                    policy.setThreadHidden(admin, id, true);
                    await(updates);
                    assertEquals("Thread hidden", title(reader));
                    assertEquals(0, panel(reader, 1).getChildCount());
                    assertEquals(0, panel(reader, 2).getChildCount());
                    assertEquals("Original", title(moderator));
                    reader.closePage();
                    page.create(replacement, visitor);
                    assertEquals("Thread hidden", title(replacement));
                    policy.setThreadHidden(admin, id, false);
                    await(updates);
                    assertEquals("Original", title(replacement));
                    assertEquals(2, panel(replacement, 2).getChildCount());
                    service.prepareReply(visitor, id).publish("Reply 3", List.of());
                    await(updates);
                    assertEquals(3, panel(replacement, 2).getChildCount());
                    assertEquals(3, panel(moderator, 3).getChildCount());
                } finally {
                    reader.closePage();
                    moderator.closePage();
                    replacement.closePage();
                }
            }
        }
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

    private static void await(ExecutorService updates) throws Exception {
        updates.submit(() -> { }).get(5, TimeUnit.SECONDS);
    }

    private static String title(RootWidget root) {
        final var body = body(root);
        return ((TextWidget) ((Section) body.getChild(0)).getChild(0)).getText();
    }

    private static Panel body(RootWidget root) {
        final var frame = (Panel) root.getChild(0);
        final var column = (Panel) frame.getChild(0);
        return (Panel) column.getChild(1);
    }

    private static Panel panel(RootWidget root, int index) {
        return (Panel) body(root).getChild(index);
    }
}
