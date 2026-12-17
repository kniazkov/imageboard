/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public final class ConfigurationTest {
    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void loadsRepositoryDefaults() throws IOException {
        final Configuration config = Configuration.load(Path.of("imageboard.json"));
        assertEquals("ru", config.language());
        assertEquals("127.0.0.1", config.moderatorIp().getHostAddress());
        assertEquals(8080, config.network().port());
        assertEquals(10, config.threadsPerPage());
        assertEquals(new Configuration.TextLimits(100, 5000), config.text());
        assertEquals(new Configuration.ImageLimits(10_000_000,
                new Configuration.ImageCopy(1024, 1024, 1_000_000),
                new Configuration.ImageCopy(300, 300, 50_000)), config.images());
        assertEquals(1, config.boards().size());
        final BoardConfiguration board = config.boards().getFirst();
        assertEquals("/b", board.route());
        assertEquals("Рандом", board.title());
        assertFalse(board.description().isBlank());
        assertEquals(100, board.capacity());
        assertEquals(500, board.bumpLimit());
    }

    @Test
    public void reloadsChangesAndSupportsTwoBoards() throws IOException {
        final Path path = write(defaults(), "alternate.json");
        final Configuration first = Configuration.load(path);
        final String second = """
                , {"code":"tech", "title":"Tech", "description":"Electronics",
                   "capacity":20,"bumpLimit":0}
                """;
        Files.writeString(path, defaults().replace("\"ru\"", "\"en\"").replace("\n  ]", second + "  ]"));
        final Configuration reloaded = Configuration.load(path);
        assertEquals("en", reloaded.language());
        assertEquals(1, first.boards().size());
        assertEquals(List.of("/b", "/tech"), reloaded.boards().stream().map(BoardConfiguration::route).toList());
        assertEquals(0, reloaded.boards().getLast().bumpLimit());
        assertEquals(path.getParent().toRealPath().resolve("data/imageboard.sqlite"), reloaded.storage().database());
        assertFalse(Files.exists(reloaded.storage().database()));
        assertFalse(Files.exists(reloaded.storage().images()));
    }

    @Test
    public void rejectsBadSyntaxAndNoBoards() throws IOException {
        reject(defaults().stripTrailing() + " {}", "Некорректный JSON");
        reject(defaults().replace("\"bumpLimit\": 500", "\"bumpLimit\": 500,"), "Некорректный JSON");
        reject(defaults().replaceFirst("(?s)\"boards\": \\[.*?\\]", "\"boards\": []"), "boards");
        reject(defaults().replace("\"code\": \"b\"", "\"code\": \"b/other\""), "boards[0].code");
    }

    @Test
    public void rejectsTwoBoardsWithSameCode() throws IOException {
        final String duplicate = """
                , {"code":"b", "title":"Another board", "description":"Different title",
                   "capacity":2,"bumpLimit":0}
                """;
        reject(defaults().replace("\n  ]", duplicate + "  ]"), "boards[1].code");
    }

    @Test
    public void rejectsInvalidLimitsLanguageAndAddresses() throws IOException {
        reject(defaults().replace("\"ru\"", "\"de\""), "language");
        reject(defaults().replaceFirst("127\\.0\\.0\\.1", "localhost"), "moderatorIp");
        reject(defaults().replaceFirst("127\\.0\\.0\\.1", "192.168.001.1"), "moderatorIp");
        reject(defaults().replace("8080", "65536"), "network.port");
        reject(defaults().replace("10000000", "0"), "images.maxUploadBytes");
        reject(defaults().replace("50000", "1.5"), "images.thumbnail.maxBytes");
        reject(defaults().replace("10000000", "99999999999"), "images.maxUploadBytes");
    }

    @Test
    public void rejectsConflictingPathsAndReportsStartupFailure() throws IOException {
        final String invalid = defaults().replace("\"uploads\"", "\"data/../data\"");
        final Path file = write(invalid, "conflict.json");
        final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        try (PrintStream err = new PrintStream(stderr, true, StandardCharsets.UTF_8);
             PrintStream out = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)) {
            assertEquals(1, Main.run(new String[]{file.toString()}, out, err));
        }
        assertTrue(stderr.toString(StandardCharsets.UTF_8).contains("storage.database / storage.images"));
        assertFalse(Files.exists(file.getParent().resolve("data")));
    }

    private void reject(String text, String expected) throws IOException {
        final Path file = write(text, "bad.json");
        final IOException error = assertThrows(IOException.class, () -> Configuration.load(file));
        assertTrue(error.getMessage(), error.getMessage().contains(expected));
    }

    private Path write(String text, String name) throws IOException {
        return Files.writeString(temporaryFolder.getRoot().toPath().resolve(name), text);
    }

    private static String defaults() throws IOException {
        return Files.readString(Path.of("imageboard.json"));
    }
}
