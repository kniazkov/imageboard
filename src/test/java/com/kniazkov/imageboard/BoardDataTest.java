/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.db.DataRecord;
import com.kniazkov.widgets.db.Draft;
import com.kniazkov.widgets.db.persistence.PersistenceException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static com.kniazkov.imageboard.BoardData.*;
import static org.junit.Assert.*;

public final class BoardDataTest {
    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void preservesRecordsWhenBoardsMoveOrDisappearFromConfiguration() throws Exception {
        final Path directory = temporary.getRoot().toPath();
        final Path config = directory.resolve("app.json");
        final int port;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
        }
        final String defaults = Files.readString(Path.of("imageboard.json")).replace("8080", Integer.toString(port));
        final String tech = """
                {"code":"tech","title":"Техника","description":"Другое","capacity":20,"bumpLimit":0}
                """;
        Files.writeString(config, defaults.replace("\"boards\": [", "\"boards\": [" + tech + ","));
        final UUID threadId;
        final UUID messageId;
        final UUID displacedId;
        try (Site site = Site.start(config)) {
            final BoardData data = site.records();
            final Draft archived = thread(data, "b", 1, 2);
            archived.model(ARCHIVED).setData(true);
            displacedId = archived.commit().getId();
            final Draft newest = thread(data, "b", 3, 5);
            newest.model(REPLIES).setData(1);
            newest.model(HIDDEN).setData(true);
            threadId = newest.commit().getId();
            thread(data, "tech", 4, 4).commit();
            final Draft message = data.store(MESSAGES).createDraft();
            message.model(THREAD).setData(threadId);
            message.model(NUMBER).setData(3);
            message.model(IP).setData("192.0.2.1");
            message.model(HIDDEN).setData(true);
            message.model(IMAGE).setData("3.png");
            message.model(THUMBNAIL).setData("3-thumb.png");
            messageId = message.commit().getId();
            final Draft sequence = data.store(SEQUENCE).createDraft();
            sequence.model(LAST_NUMBER).setData(5);
            sequence.commit();
            final Draft blocked = data.store(BLOCKS).createDraft();
            blocked.model(IP).setData("192.0.2.1");
            blocked.commit();
        }
        assertTrue(Files.isRegularFile(directory.resolve("data/imageboard.sqlite")));
        assertFalse(Files.exists(directory.resolve("uploads")));
        Files.writeString(config, defaults.replace("\n  ]", "," + tech + "  ]"));
        try (Site site = Site.start(config)) {
            assertEquals(1, site.records().threads("tech").getRecords().size());
            assertEquals(threadId, site.records().threads("b").getRecords().getFirst().getId());
        }
        Files.writeString(config, defaults);
        try (Site site = Site.start(config)) {
            final BoardData data = site.records();
            final List<DataRecord> rows = data.threads("b").getRecords();
            assertEquals(List.of(threadId, displacedId), rows.stream().map(DataRecord::getId).toList());
            assertTrue(rows.getFirst().model(HIDDEN).getData());
            assertEquals(Integer.valueOf(1), rows.getFirst().model(REPLIES).getData());
            assertTrue(rows.getLast().model(ARCHIVED).getData());
            assertEquals(1, data.threads("tech").getRecords().size());
            final DataRecord message = data.messages(threadId).getRecords().getFirst();
            assertEquals(messageId, message.getId());
            assertEquals(Integer.valueOf(3), message.model(NUMBER).getData());
            assertTrue(message.model(HIDDEN).getData());
            assertEquals("3.png", message.model(IMAGE).getData());
            assertEquals("3-thumb.png", message.model(THUMBNAIL).getData());
            assertEquals("192.0.2.1", message.model(IP).getData());
            assertEquals("192.0.2.1", data.store(BLOCKS).getRecords().getFirst().model(IP).getData());
            assertEquals(Integer.valueOf(5), data.store(SEQUENCE).getRecords().getFirst().model(LAST_NUMBER).getData());
        }
    }

    @Test
    public void publishesOnlyCommittedSnapshotsAndRollsBackOnSqliteFailure() throws Exception {
        final Path path = temporary.getRoot().toPath().resolve("board.sqlite");
        try (BoardData data = BoardData.open(path)) {
            final List<List<UUID>> first = new ArrayList<>();
            final List<List<UUID>> second = new ArrayList<>();
            try (var a = data.threads("b").subscribeSnapshots(rows -> first.add(ids(rows)));
                 var b = data.threads("b").subscribeSnapshots(rows -> second.add(ids(rows)))) {
                final List<DataRecord> committed = data.database().commit(
                        List.of(thread(data, "b", 1, 1), thread(data, "b", 2, 2)), List.of());
                assertEquals(List.of(List.of(), List.of(committed.getLast().getId(), committed.getFirst().getId())), first);
                assertEquals(first, second);

                // Only inject a storage failure; all record mutations still use Widgets.
                try (var connection = DriverManager.getConnection("jdbc:sqlite:" + path);
                     var sql = connection.createStatement()) {
                    sql.execute("CREATE TRIGGER reject_sequence BEFORE INSERT ON db_record"
                            + " WHEN NEW.store_name = 'sequence' BEGIN SELECT RAISE(ABORT, 'fixture'); END");
                }
                final Draft sequence = data.store(SEQUENCE).createDraft();
                sequence.model(LAST_NUMBER).setData(3);
                assertThrows(PersistenceException.class, () -> data.database().commit(
                        List.of(thread(data, "b", 3, 3), sequence), List.of()));
                assertEquals(2, data.threads("b").getRecords().size());
                assertTrue(data.store(SEQUENCE).getRecords().isEmpty());
                assertEquals(2, first.size());
                assertEquals(first, second);
            }
            thread(data, "b", 4, 4).commit();
            assertEquals(2, first.size());
            assertEquals(first, second);
        }
        try (BoardData reopened = BoardData.open(path)) {
            assertEquals(List.of(4, 2, 1), reopened.threads("b").getRecords().stream()
                    .map(row -> row.model(FIRST_NUMBER).getData()).toList());
            assertTrue(reopened.store(SEQUENCE).getRecords().isEmpty());
        }
    }

    private static Draft thread(BoardData data, String board, int number, int bump) {
        final Draft draft = data.store(THREADS).createDraft();
        draft.model(BOARD).setData(board);
        draft.model(FIRST_NUMBER).setData(number);
        draft.model(BUMP_KEY).setData(bump);
        return draft;
    }

    private static List<UUID> ids(List<DataRecord> rows) {
        return rows.stream().map(DataRecord::getId).toList();
    }
}
