/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public final class AttachmentImagesTest {
    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void enforcesTenMillionByteBoundaryAndChecksContent() throws Exception {
        final Configuration config = config("uploads", 10_000_000, 32, 8000);
        final var images = new AttachmentImages(config);
        final byte[] jpeg = encode(colourImage(80, 40, Color.RED), "jpeg");
        final byte[] boundary = withComments(jpeg, 10_000_000);
        final Path upload = upload("boundary.unknown", boundary);
        assertEquals(10_000_000, Files.size(upload));
        assertEquals("image/jpeg", images.store(upload).main().contentType());
        Files.write(upload, withComments(jpeg, 10_000_001));
        assertTrue(assertThrows(IOException.class, () -> images.store(upload)).getMessage().contains("byte limit"));
        assertThrows(IOException.class, () -> images.store(upload("not-png.png",
                encode(colourImage(2, 2, Color.RED), "bmp"))));
        assertThrows(IOException.class, () -> images.store(upload("incomplete.jpg",
                new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff})));
    }

    @Test
    public void keepsOrientationAndUsesIndependentGeometricAndByteLimits() throws Exception {
        final BufferedImage input = colourImage(80, 40, Color.RED);
        for (int y = 0; y < 40; y++) {
            for (int x = 40; x < 80; x++) {
                input.setRGB(x, y, Color.BLUE.getRGB());
            }
        }
        final byte[] jpeg = encode(input, "jpeg");
        final var exif = new ByteArrayOutputStream();
        exif.write(jpeg, 0, 2);
        // EXIF orientation 6 rotates this landscape test image clockwise.
        exif.write(new byte[]{
            (byte) 0xff, (byte) 0xe1, 0, 34, 'E', 'x', 'i', 'f', 0, 0,
            'I', 'I', 42, 0, 8, 0, 0, 0, 1, 0, 0x12, 1, 3, 0, 1, 0, 0, 0,
            6, 0, 0, 0, 0, 0, 0, 0
        });
        exif.write(jpeg, 2, jpeg.length - 2);
        final Path source = upload("camera.data", exif.toByteArray());
        final Configuration a = config("a", 10_000_000, 32, 8000);
        final Configuration b = config("b", 10_000_000, 16, 2000);
        final var first = new AttachmentImages(a).store(source);
        final var second = new AttachmentImages(b).store(source);
        final BufferedImage main = verify(a, first.main(), 40, 80, 20000, "image/jpeg");
        assertTrue((main.getRGB(10, 4) >> 16 & 255) > 160);
        assertTrue((main.getRGB(10, 76) & 255) > 160);
        verify(a, first.thumbnail(), 16, 32, 8000, "image/jpeg");
        verify(b, second.thumbnail(), 8, 16, 2000, "image/jpeg");
        assertArrayEquals(Files.readAllBytes(path(a, first.main())), Files.readAllBytes(path(b, second.main())));
    }

    @Test
    public void acceptsPngAndHeicAndChoosesServerKeys() throws Exception {
        final Configuration config = config("uploads", 10_000_000, 32, 8000);
        final var images = new AttachmentImages(config);
        final byte[] png = encode(colourImage(24, 12, Color.RED), "png");
        final var one = images.store(upload("camera.jpg", png));
        final var two = images.store(upload("camera.jpg", png));
        verify(config, one.main(), 24, 12, 20000, "image/png");
        verify(config, one.thumbnail(), 24, 12, 8000, "image/png");
        assertNotEquals(one.main().key(), two.main().key());
        assertTrue(Files.isRegularFile(path(config, one.main())));
        assertTrue(Files.isRegularFile(path(config, two.main())));
        assertFalse(one.main().key().contains("camera"));
        try (var source = Objects.requireNonNull(getClass().getResourceAsStream("/images/static-heic.heic"))) {
            final var heic = images.store(upload("heic-without-extension", source.readAllBytes()));
            verify(config, heic.main(), 64, 64, 20000, "image/jpeg");
            verify(config, heic.thumbnail(), 32, 32, 8000, "image/jpeg");
        }
    }

    @Test
    public void preservesAnimationOrFallsBackToItsActualFirstFramePerCopy() throws Exception {
        final Path source = upload("movie.data", animation());
        final Configuration roomy = config("roomy", 10_000_000, 12, 8000);
        final var animated = new AttachmentImages(roomy).store(source);
        assertEquals("image/gif", animated.thumbnail().contentType());
        final byte[] originalMain = Files.readAllBytes(path(roomy, animated.main()));
        try (var stream = ImageIO.createImageInputStream(path(roomy, animated.thumbnail()).toFile())) {
            final var reader = ImageIO.getImageReaders(stream).next();
            try {
                reader.setInput(stream);
                assertEquals(40, reader.getNumImages(true));
                assertTrue((reader.read(1).getRGB(4, 4) & 255) > 150);
            } finally {
                reader.dispose();
            }
        }
        final int cap = animated.thumbnail().bytes() - 1;
        final Configuration tight = config("tight", 10_000_000, 12, cap);
        final var still = new AttachmentImages(tight).store(source);
        final BufferedImage fallback = verify(tight, still.thumbnail(), 12, 8, cap, "image/jpeg");
        final int pixel = fallback.getRGB(4, 4);
        assertTrue((pixel >> 16 & 255) > 160);
        assertTrue((pixel & 255) < 80);
        assertArrayEquals(originalMain, Files.readAllBytes(path(tight, still.main())));
    }

    @Test
    public void cleansUpWhenSecondWriteFails() throws Exception {
        final Configuration config = config("uploads", 10_000_000, 32, 8000);
        final AtomicInteger writes = new AtomicInteger();
        final var images = new AttachmentImages(config, (path, data) -> {
            Files.write(path, data);
            if (writes.incrementAndGet() == 2) {
                try (var files = Files.list(config.storage().images())) {
                    assertTrue(files.allMatch(file -> file.getFileName().toString().startsWith(".pending-")));
                }
                throw new IOException("second copy failed");
            }
        });
        assertThrows(IOException.class, () -> images.store(upload("source.png",
                encode(colourImage(24, 12, Color.RED), "png"))));
        assertEquals(2, writes.get());
        try (var files = Files.list(config.storage().images())) {
            assertEquals(0, files.count());
        }
    }

    private Configuration config(String directory, int maxUpload, int thumbWidth, int thumbBytes) throws IOException {
        final String settings = Files.readString(Path.of("imageboard.json"))
                .replace("\"uploads\"", "\"" + directory + "\"")
                .replace("10000000", Integer.toString(maxUpload))
                .replace("1024", "80").replace("\"maxBytes\": 1000000", "\"maxBytes\": 20000")
                .replace("300", Integer.toString(thumbWidth)).replace("50000", Integer.toString(thumbBytes));
        return Configuration.load(Files.writeString(temporary.getRoot().toPath().resolve("config.json"), settings));
    }

    private Path upload(String name, byte[] bytes) throws IOException {
        return Files.write(temporary.getRoot().toPath().resolve(name), bytes);
    }

    private static Path path(Configuration config, AttachmentImages.ImageFile file) {
        return config.storage().images().resolve(file.key());
    }

    private static BufferedImage verify(Configuration config, AttachmentImages.ImageFile file,
                                        int width, int height, int cap, String mime) throws IOException {
        assertEquals(mime, file.contentType());
        assertEquals(width, file.width());
        assertEquals(height, file.height());
        assertTrue(file.bytes() <= cap);
        assertEquals(Files.size(path(config, file)), file.bytes());
        final BufferedImage raster = ImageIO.read(path(config, file).toFile());
        assertNotNull(raster);
        assertEquals(width, raster.getWidth());
        assertEquals(height, raster.getHeight());
        return raster;
    }

    private static BufferedImage colourImage(int width, int height, Color colour) {
        final BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        final var graphics = image.createGraphics();
        try {
            graphics.setColor(colour);
            graphics.fillRect(0, 0, width, height);
        } finally {
            graphics.dispose();
        }
        return image;
    }

    private static byte[] encode(BufferedImage image, String format) throws IOException {
        final var output = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, format, output));
        return output.toByteArray();
    }

    private static byte[] animation() throws IOException {
        final var buffer = new ByteArrayOutputStream();
        final var writer = ImageIO.getImageWritersByFormatName("gif").next();
        try (var output = ImageIO.createImageOutputStream(buffer)) {
            writer.setOutput(output);
            writer.prepareWriteSequence(null);
            for (int index = 0; index < 40; index++) {
                writer.writeToSequence(new IIOImage(colourImage(12, 8, index % 2 == 0 ? Color.RED : Color.BLUE),
                        null, null), null);
            }
            writer.endWriteSequence();
        } finally {
            writer.dispose();
        }
        return buffer.toByteArray();
    }

    private static byte[] withComments(byte[] jpeg, int exactLength) throws IOException {
        final var buffer = new ByteArrayOutputStream(exactLength);
        final var output = new DataOutputStream(buffer);
        output.write(jpeg, 0, 2);
        final byte[] padding = new byte[65_000];
        for (int remaining = exactLength - jpeg.length; remaining > 0;) {
            // Fill the requested size with valid, ignorable JPEG comment segments.
            int chunk = Math.min(remaining, padding.length);
            if (remaining > chunk && remaining - chunk < 4) {
                chunk -= 4;
            }
            output.writeShort(0xfffe);
            output.writeShort(chunk - 2);
            output.write(padding, 0, chunk - 4);
            remaining -= chunk;
        }
        output.write(jpeg, 2, jpeg.length - 2);
        return buffer.toByteArray();
    }
}
