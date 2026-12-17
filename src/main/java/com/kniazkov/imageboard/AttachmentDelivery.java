/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.webserver.ContentType;
import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.base.ProtectedResourceSource;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Uncached delivery of already-processed attachments, never a public directory mount. */
final class AttachmentDelivery {
    // Board slugs must start with an alphanumeric character.
    private static final String PREFIX = "/_attachments/";
    private final Path directory;
    private final Configuration.ImageLimits limits;
    private final Visibility visibility;

    AttachmentDelivery(Configuration configuration, Visibility visibility) {
        this.directory = configuration.storage().images();
        this.limits = configuration.images();
        this.visibility = visibility;
    }

    static String url(UUID message, Variant variant) {
        return PREFIX + Objects.requireNonNull(message) + "/" + variant.path;
    }

    ProtectedResourceSource source() {
        return new ProtectedResourceSource(PREFIX, this::resolve);
    }

    private Optional<ProtectedResourceSource.Resource> resolve(String request, Optional<InetAddress> peer)
            throws IOException {
        final String[] parts = request.split("/", -1);
        if (peer.isEmpty() || parts.length != 2) {
            return Optional.empty();
        }
        final UUID id = canonicalId(parts[0]);
        final Variant variant = switch (parts[1]) {
            case "main" -> Variant.MAIN;
            case "thumbnail" -> Variant.THUMBNAIL;
            default -> null;
        };
        if (id == null || variant == null) {
            return Optional.empty();
        }
        final PageContext identity = new PageContext() {
            @Override
            public Optional<InetAddress> getRemoteAddress() {
                return peer;
            }
        };
        // The URL contains a message ID, never a storage key. Look up permission before touching files.
        final Optional<String> key = visibleKey(identity, id, variant);
        if (key.isEmpty()) {
            return Optional.empty();
        }
        final Stored file = storedFile(key.orElseThrow(), variant);
        if (file == null) {
            return Optional.empty();
        }
        final int max = variant == Variant.MAIN ? limits.main().maxBytes() : limits.thumbnail().maxBytes();
        final byte[] bytes = read(file.path(), max);
        if (bytes == null || !file.format().matches(bytes) || !key.equals(visibleKey(identity, id, variant))) {
            return Optional.empty();
        }
        // Only the original stored bytes and a verified media type leave the handler.
        return Optional.of(new ProtectedResourceSource.Resource(file.format().type, new ByteArrayInputStream(bytes)));
    }

    private Optional<String> visibleKey(PageContext context, UUID id, Variant variant) {
        return visibility.visibleMessage(context, id)
                .map(row -> variant == Variant.MAIN ? row.image() : row.thumbnail())
                .filter(key -> !key.isEmpty());
    }

    private Stored storedFile(String key, Variant variant) {
        final String[] parts = key.split("/", -1);
        if (parts.length != 3 || canonicalId(parts[0]) == null || !variant.path.equals(parts[1])) {
            return null;
        }
        final Format format = switch (parts[2]) {
            case "image.jpg" -> Format.JPEG;
            case "image.png" -> Format.PNG;
            case "image.gif" -> Format.GIF;
            default -> null;
        };
        if (format == null) {
            return null;
        }
        final Path bundle = directory.resolve(parts[0]);
        final Path copy = bundle.resolve(variant.path);
        final Path path = copy.resolve(parts[2]);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(bundle, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(copy, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        return new Stored(path, format);
    }

    private static byte[] read(Path path, int maximum) throws IOException {
        try (FileChannel file = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            final long size = file.size();
            if (size <= 0 || size > maximum || size > Integer.MAX_VALUE - 8) {
                return null;
            }
            final ByteBuffer bytes = ByteBuffer.allocate((int) size);
            while (bytes.hasRemaining()) {
                if (file.read(bytes) < 0) {
                    return null;
                }
            }
            return file.size() == size ? bytes.array() : null;
        } catch (java.nio.file.NoSuchFileException missing) {
            return null;
        }
    }

    private static UUID canonicalId(String text) {
        if (text.length() != 36) {
            return null;
        }
        try {
            final UUID id = UUID.fromString(text);
            return text.equals(id.toString()) ? id : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    enum Variant {
        MAIN("main"), THUMBNAIL("thumbnail");

        private final String path;

        Variant(String path) {
            this.path = path;
        }
    }

    private enum Format {
        JPEG(ContentType.IMAGE_JPEG, 0xff, 0xd8, 0xff),
        PNG(ContentType.IMAGE_PNG, 0x89, 'P', 'N', 'G', 13, 10, 26, 10),
        GIF(ContentType.IMAGE_GIF, 'G', 'I', 'F', '8');

        private final ContentType type;
        private final int[] signature;

        Format(ContentType type, int... signature) {
            this.type = type;
            this.signature = signature;
        }

        boolean matches(byte[] bytes) {
            if (bytes.length < signature.length) {
                return false;
            }
            for (int i = 0; i < signature.length; i++) {
                if (Byte.toUnsignedInt(bytes[i]) != signature[i]) {
                    return false;
                }
            }
            return this != GIF || (bytes.length >= 6 && (bytes[4] == '7' || bytes[4] == '9') && bytes[5] == 'a');
        }
    }

    private record Stored(Path path, Format format) { }
}
