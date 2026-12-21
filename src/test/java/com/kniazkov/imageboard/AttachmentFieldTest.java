/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.Options;
import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.controller.UploadEvent;
import com.kniazkov.widgets.view.FileLoader;
import com.kniazkov.widgets.view.RootWidget;
import com.kniazkov.widgets.view.Section;
import com.kniazkov.widgets.view.Stack;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import javax.imageio.ImageIO;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public final class AttachmentFieldTest {
    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void laterSelectionWinsAndOnlyPublishedCopiesSurviveRetirement() throws Exception {
        final Path directory = temporary.getRoot().toPath();
        final Path settings = directory.resolve("app.json");
        Files.copy(Path.of("imageboard.json"), settings);
        final var config = Configuration.load(settings);
        final var reader = peer("127.0.0.2");
        final var oldWriter = new CountDownLatch(1);
        final var releaseOld = new CountDownLatch(1);
        final var first = new AtomicBoolean(true);
        final var images = new AttachmentImages(config, (path, bytes) -> {
            if (first.getAndSet(false)) {
                oldWriter.countDown();
                // Simulate ordinary image work that finishes even after a new selection cancels it.
                while (releaseOld.getCount() != 0) {
                    try {
                        releaseOld.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException cancelled) {
                        Thread.interrupted();
                    }
                }
            }
            Files.write(path, bytes);
        });
        try (BoardData data = BoardData.open(config.storage().database());
             var tasks = Executors.newSingleThreadScheduledExecutor()) {
            final var policy = new Moderation(data, config.moderatorIp());
            final var publisher = new ThreadPublication(config, data, policy);
            final var limits = AttachmentField.configureUploads(new Options.Builder(), config.images().maxUploadBytes(),
                    directory.resolve("private-upload")).build();
            final var page = new RootWidget(limits);
            final var other = new RootWidget(limits);
            final var field = field(page, images, policy, reader, tasks);
            final var independent = field(other, images, policy, reader, tasks);
            try {
                assertTrue(field.readyToSubmit(false).getData());
                assertFalse(field.readyToSubmit(true).getData());
                send(page, field, limits, 1, image(12, 8), "first.png");
                assertTrue(oldWriter.await(5, TimeUnit.SECONDS));
                assertFalse(field.readyToSubmit(false).getData());
                assertTrue(independent.readyToSubmit(false).getData());
                send(page, field, limits, 2, image(24, 16), "second.png");
                await(() -> field.readyToSubmit(true).getData());
                assertEquals(24, field.attachments(true).getFirst().main().width());
                releaseOld.countDown();
                await(() -> count(config.storage().images()) == 1);

                final var copies = List.copyOf(field.attachments(true));
                publisher.prepare(reader, "b").publish("Synthetic", "Post", copies);
                page.execute(field::reset);
                assertTrue(field.readyToSubmit(false).getData());
                assertEquals(1, count(config.storage().images()));

                send(other, independent, limits, 1, image(16, 8), "private.png");
                await(() -> independent.readyToSubmit(true).getData());
                final var message = data.store(BoardData.MESSAGES).getRecords().getFirst().getId();
                policy.setBlocked(peer("127.0.0.1"), message, true);
                await(() -> !independent.readyToSubmit(false).getData());
                await(() -> count(config.storage().images()) == 1);
                policy.setBlocked(peer("127.0.0.1"), message, false);
                await(() -> independent.readyToSubmit(false).getData());
                assertFalse(independent.readyToSubmit(true).getData());
                send(other, independent, limits, 2, image(14, 8), "close.png");
                await(() -> independent.readyToSubmit(true).getData());
                other.closePage();
                await(() -> count(config.storage().images()) == 1);
                await(() -> count(directory.resolve("private-upload")) == 0);
                assertTrue(Files.isRegularFile(config.storage().images().resolve(copies.getFirst().main().key())));
            } finally {
                releaseOld.countDown();
                page.closePage();
                other.closePage();
            }
        }
    }

    private static AttachmentField field(RootWidget root, AttachmentImages images, Moderation policy, PageContext peer,
                                         java.util.concurrent.ScheduledExecutorService tasks) {
        final var field = new AttachmentField(images, policy, peer, ResourceBundle.getBundle("imageboard", Locale.ENGLISH),
                10_000_000, tasks, work -> tasks.execute(() -> root.execute(work)));
        root.add(field);
        return field;
    }

    private static void send(RootWidget root, AttachmentField field, Options options, int id, byte[] bytes, String name) {
        final var actions = (Stack) field.getChild(0);
        final var loader = (FileLoader) ((Section) actions.getChild(0)).getChild(0);
        final var event = new UploadEvent();
        event.fileId = id;
        event.name = name;
        event.type = "image/png";
        event.size = bytes.length;
        event.totalChunks = 1;
        assertTrue(bytes.length <= options.getChunkSize());
        root.execute(() -> loader.handleUploadEvent(event));
        loader.handleUploadChunk(id, 0, bytes);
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

    private static byte[] image(int width, int height) throws IOException {
        final var buffer = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB), "png", buffer);
        return buffer.toByteArray();
    }

    private static long count(Path directory) {
        if (!Files.isDirectory(directory)) {
            return 0;
        }
        try (var contents = Files.list(directory)) {
            return contents.count();
        } catch (IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    private static void await(BooleanSupplier condition) throws Exception {
        for (int attempt = 0; attempt < 200; attempt++) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25);
        }
        fail("Attachment state did not settle");
    }
}
