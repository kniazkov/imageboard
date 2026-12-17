/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.json.JsonArray;
import com.kniazkov.json.JsonElement;
import com.kniazkov.json.JsonException;
import com.kniazkov.json.JsonObject;
import com.kniazkov.json.JsonParser;
import com.kniazkov.json.JsonParsingMode;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Validated settings loaded before a network listener or data store is opened. */
public record Configuration(String language, InetAddress moderatorIp, Network network, Storage storage,
                            int threadsPerPage, TextLimits text, ImageLimits images,
                            List<BoardConfiguration> boards) {
    private static final Pattern BOARD_CODE = Pattern.compile("[a-z0-9][a-z0-9_-]*");
    private static final Pattern OCTET = Pattern.compile("0|[1-9][0-9]{0,2}");
    private static final Pattern IPV6_CHARACTERS = Pattern.compile("[0-9a-fA-F:.]+");

    public Configuration {
        boards = List.copyOf(boards);
    }

    public record Network(InetAddress bindAddress, int port) { }

    public record Storage(Path database, Path images) { }

    public record TextLimits(int maxTitleChars, int maxMessageChars) { }

    public record ImageLimits(int maxUploadBytes, ImageCopy main, ImageCopy thumbnail) { }

    public record ImageCopy(int maxWidth, int maxHeight, int maxBytes) { }

    public static Configuration load(Path file) throws IOException {
        final Path absolute = file.toAbsolutePath().normalize();
        final JsonElement root;
        try (var reader = Files.newBufferedReader(absolute, StandardCharsets.UTF_8)) {
            root = new JsonParser().setMode(JsonParsingMode.STRICT).parse(reader);
        } catch (JsonException exception) {
            throw new IOException("Некорректный JSON: " + absolute + ": " + exception.getMessage(), exception);
        }
        try {
            return read(object(root, "$"), absolute.getParent());
        } catch (IllegalArgumentException exception) {
            throw new IOException(absolute + ": " + exception.getMessage(), exception);
        }
    }

    private static Configuration read(JsonObject root, Path base) throws IOException {
        final String language = string(root, "language", "");
        if (!Set.of("ru", "en").contains(language)) {
            throw invalid("language", "ожидается ru или en");
        }
        final InetAddress moderator = address(string(root, "moderatorIp", ""), "moderatorIp");
        final JsonObject network = object(root.get("network"), "network");
        final Network listener = new Network(address(string(network, "bindAddress", "network."),
                "network.bindAddress"), integer(network, "port", "network.", 1, 65535));

        final JsonObject storage = object(root.get("storage"), "storage");
        final Path database = path(storage, "database", base);
        final Path uploads = path(storage, "images", base);
        if (database.startsWith(uploads) || uploads.startsWith(database)) {
            throw invalid("storage.database / storage.images", "пути данных пересекаются");
        }
        if (Files.exists(database) && !Files.isRegularFile(database)) {
            throw invalid("storage.database", "ожидается путь к файлу");
        }
        if (Files.exists(uploads) && !Files.isDirectory(uploads)) {
            throw invalid("storage.images", "ожидается путь к каталогу");
        }

        final JsonObject text = object(root.get("text"), "text");
        final JsonObject images = object(root.get("images"), "images");
        return new Configuration(language, moderator, listener, new Storage(database, uploads),
                positive(root, "threadsPerPage", ""),
                new TextLimits(positive(text, "maxTitleChars", "text."), positive(text, "maxMessageChars", "text.")),
                new ImageLimits(integer(images, "maxUploadBytes", "images.", 1, AttachmentImages.MAX_UPLOAD_BYTES), copy(images, "main"),
                        copy(images, "thumbnail")),
                boards(root.get("boards")));
    }

    private static ImageCopy copy(JsonObject images, String name) {
        final String label = "images." + name;
        final JsonObject copy = object(images.get(name), label);
        return new ImageCopy(positive(copy, "maxWidth", label + "."),
                positive(copy, "maxHeight", label + "."), positive(copy, "maxBytes", label + "."));
    }

    private static List<BoardConfiguration> boards(JsonElement value) {
        if (!(value instanceof JsonArray array) || array.isEmpty()) {
            throw invalid("boards", "ожидается непустой массив досок");
        }
        final List<BoardConfiguration> boards = new ArrayList<>();
        final Set<String> codes = new HashSet<>();
        for (int index = 0; index < array.size(); index++) {
            final String label = "boards[" + index + "]";
            final JsonObject board = object(array.get(index), label);
            final String prefix = label + ".";
            final String code = string(board, "code", prefix);
            // Keeping each code to one URL segment also rules out aliased routes.
            if (!BOARD_CODE.matcher(code).matches()) {
                throw invalid(prefix + "code", "ожидается один сегмент URL из строчных латинских букв, цифр, _ и -");
            }
            if (!codes.add(code)) {
                throw invalid(prefix + "code", "повторяющийся код доски: " + code);
            }
            boards.add(new BoardConfiguration(code, string(board, "title", prefix),
                    string(board, "description", prefix), positive(board, "capacity", prefix),
                    integer(board, "bumpLimit", prefix, 0, Integer.MAX_VALUE)));
        }
        return boards;
    }

    private static JsonObject object(JsonElement value, String label) {
        if (value instanceof JsonObject object) {
            return object;
        }
        throw invalid(label, "ожидается объект JSON");
    }

    private static String string(JsonObject object, String key, String prefix) {
        final JsonElement value = object.get(key);
        if (value != null && value.isString() && !value.stringValue().isBlank()) {
            return value.stringValue();
        }
        throw invalid(prefix + key, "ожидается непустая строка");
    }

    private static int positive(JsonObject object, String key, String prefix) {
        return integer(object, key, prefix, 1, Integer.MAX_VALUE);
    }

    private static int integer(JsonObject object, String key, String prefix, int min, int max) {
        final JsonElement value = object.get(key);
        if (value != null && value.isNumber()) {
            try {
                final int number = value.decimalValueOrThrow().intValueExact();
                if (number >= min && number <= max) {
                    return number;
                }
            } catch (ArithmeticException ignored) {
                // Fractional values and overflow are invalid, not rounded or truncated.
            }
        }
        throw invalid(prefix + key, "ожидается целое число от " + min + " до " + max);
    }

    static InetAddress address(String value, String label) {
        try {
            if (value.indexOf(':') >= 0 && IPV6_CHARACTERS.matcher(value).matches()) {
                // With a colon and only literal characters, Java parses IPv6 without DNS.
                return InetAddress.getByName(value);
            }
            final String[] parts = value.split("\\.", -1);
            if (parts.length == 4) {
                final byte[] bytes = new byte[4];
                for (int index = 0; index < bytes.length; index++) {
                    if (!OCTET.matcher(parts[index]).matches() || Integer.parseInt(parts[index]) > 255) {
                        throw invalid(label, "ожидается IP-адрес");
                    }
                    bytes[index] = (byte) Integer.parseInt(parts[index]);
                }
                return InetAddress.getByAddress(bytes);
            }
        } catch (UnknownHostException ignored) {
            // The input is invalid, rather than a name to resolve.
        }
        throw invalid(label, "ожидается IP-адрес");
    }

    private static Path path(JsonObject storage, String key, Path base) throws IOException {
        final String label = "storage." + key;
        try {
            final Path normalized = base.resolve(string(storage, key, "storage.")).normalize();
            return canonicalize(normalized);
        } catch (InvalidPathException exception) {
            throw invalid(label, "некорректный путь");
        } catch (IOException exception) {
            throw new IOException(label + ": " + exception.getMessage(), exception);
        }
    }

    private static Path canonicalize(Path path) throws IOException {
        // Resolve existing symbolic links even when the last component does not exist yet.
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return path.toRealPath();
        }
        final Path parent = path.getParent();
        if (parent == null) {
            return path;
        }
        final Path resolved = canonicalize(parent);
        if (Files.exists(resolved) && !Files.isDirectory(resolved)) {
            throw new IOException("родительский путь не является каталогом: " + resolved);
        }
        return resolved.resolve(path.getFileName());
    }

    private static IllegalArgumentException invalid(String field, String reason) {
        return new IllegalArgumentException(field + ": " + reason);
    }
}
