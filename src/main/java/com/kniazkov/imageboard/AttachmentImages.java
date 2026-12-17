/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.images.GifDecodeLimits;
import com.kniazkov.widgets.images.ImageDecodeLimits;
import com.kniazkov.widgets.images.ImageOutputLimits;
import com.kniazkov.widgets.images.ImageProcessor;
import com.kniazkov.widgets.images.ProcessedImage;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/** Converts one temporary upload into a pair of independently bounded stored images. */
final class AttachmentImages {
    // Even an enlarged configured input budget cannot override the decoder's hard safety limits.
    static final int MAX_UPLOAD_BYTES = ImageDecodeLimits.defaults().maxEncodedBytes();

    private final Path directory;
    private final ImageDecodeLimits inputLimits;
    private final GifDecodeLimits gifLimits;
    private final ImageOutputLimits mainLimit;
    private final ImageOutputLimits thumbnailLimit;
    private final CopyWriter writer;

    AttachmentImages(Configuration config) {
        this(config, (path, bytes) -> Files.write(path, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE));
    }

    AttachmentImages(Configuration config, CopyWriter writer) {
        final Configuration.ImageLimits limits = config.images();
        directory = config.storage().images();
        final ImageDecodeLimits policy = ImageDecodeLimits.defaults();
        inputLimits = new ImageDecodeLimits(limits.maxUploadBytes(),
                policy.maxDimension(), policy.maxPixels(), policy.maxWorkingBytes());
        final GifDecodeLimits animation = GifDecodeLimits.defaults();
        gifLimits = new GifDecodeLimits(inputLimits, animation.maxFrames(), animation.maxFramePixels());
        mainLimit = output(limits.main());
        thumbnailLimit = output(limits.thumbnail());
        this.writer = writer;
    }

    Copies store(Path upload) throws IOException {
        final byte[] source = read(upload);
        final boolean gif = isGif(source);
        // Both outputs use the same original; the thumbnail never uses the re-encoded main image.
        final ProcessedImage main = convert(source, gif, mainLimit);
        final ProcessedImage thumbnail = convert(source, gif, thumbnailLimit);
        final String key = UUID.randomUUID().toString();
        final ImageFile first = metadata(key, "main", main);
        final ImageFile second = metadata(key, "thumbnail", thumbnail);
        Files.createDirectories(directory);
        final Path pending = Files.createTempDirectory(directory, ".pending-");
        final Path target = directory.resolve(key);
        final Path pendingMain = pending.resolve("main").resolve(fileName(main.contentType()));
        final Path pendingThumbnail = pending.resolve("thumbnail").resolve(fileName(thumbnail.contentType()));
        try {
            Files.createDirectory(pendingMain.getParent());
            writer.write(pendingMain, main.data());
            Files.createDirectory(pendingThumbnail.getParent());
            writer.write(pendingThumbnail, thumbnail.data());
            // Rename the complete bundle in one filesystem operation. Do not expose partial copies.
            Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE);
            return new Copies(first, second);
        } catch (IOException | RuntimeException failure) {
            for (Path path : new Path[]{pendingThumbnail, pendingMain, pendingThumbnail.getParent(),
                    pendingMain.getParent(), pending}) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    private byte[] read(Path upload) throws IOException {
        if (!Files.isRegularFile(upload, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Attachment is not a regular file");
        }
        try (FileChannel channel = FileChannel.open(upload, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            final int maximum = inputLimits.maxEncodedBytes();
            if (channel.size() > maximum) {
                throw new IOException("Attachment exceeds input byte limit");
            }
            // Read only from this handle and leave one sentinel byte for an upload changed after stat.
            final byte[] bytes = Channels.newInputStream(channel).readNBytes(maximum + 1);
            if (bytes.length > maximum) {
                throw new IOException("Attachment exceeds input byte limit");
            }
            return bytes;
        }
    }

    private ProcessedImage convert(byte[] source, boolean gif, ImageOutputLimits limit) throws IOException {
        if (gif) {
            return ImageProcessor.processGif(source, gifLimits, limit, true);
        }
        // Widgets uses ImageLoader after checking JPEG, PNG or HEIC from the bytes, not the name.
        return ImageProcessor.processStatic(source, inputLimits, limit);
    }

    private static boolean isGif(byte[] source) {
        return source.length >= 6 && source[0] == 'G' && source[1] == 'I' && source[2] == 'F'
                && source[3] == '8' && (source[4] == '7' || source[4] == '9') && source[5] == 'a';
    }

    private static ImageOutputLimits output(Configuration.ImageCopy specification) {
        return new ImageOutputLimits(specification.maxWidth(), specification.maxHeight(), specification.maxBytes());
    }

    private static ImageFile metadata(String key, String variant, ProcessedImage image) throws IOException {
        return new ImageFile(key + "/" + variant + "/" + fileName(image.contentType()),
                image.width(), image.height(), image.encodedSize(), image.contentType());
    }

    private static String fileName(String type) throws IOException {
        return switch (type) {
            case "image/jpeg" -> "image.jpg";
            case "image/png" -> "image.png";
            case "image/gif" -> "image.gif";
            default -> throw new IOException("Unexpected encoded image type");
        };
    }

    record Copies(ImageFile main, ImageFile thumbnail) { }

    record ImageFile(String key, int width, int height, int bytes, String contentType) { }

    @FunctionalInterface
    interface CopyWriter {
        void write(Path path, byte[] bytes) throws IOException;
    }
}
