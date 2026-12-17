/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.db.Database;
import com.kniazkov.widgets.db.Field;
import com.kniazkov.widgets.db.LiveRecordSet;
import com.kniazkov.widgets.db.Schema;
import com.kniazkov.widgets.db.Store;
import com.kniazkov.widgets.db.ValueType;
import com.kniazkov.widgets.db.persistence.PersistenceException;
import com.kniazkov.widgets.db.persistence.jdbc.JdbcPersistence;
import com.kniazkov.widgets.db.persistence.jdbc.SqliteDialect;
import com.kniazkov.widgets.db.query.Query;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

/** Shared, reactive data for all board and thread pages. */
final class BoardData implements AutoCloseable {
    static final String THREADS = "threads";
    static final String MESSAGES = "messages";
    static final String SEQUENCE = "sequence";
    static final String BLOCKS = "blocks";

    // A code survives configuration reorder and removal; never use the board's array index.
    static final Field<String> BOARD = new Field<>(ValueType.STRING, "board");
    static final Field<String> TITLE = new Field<>(ValueType.STRING, "title");
    static final Field<Integer> FIRST_NUMBER = new Field<>(ValueType.INTEGER, "first_number");
    static final Field<Integer> REPLIES = new Field<>(ValueType.INTEGER, "replies");
    static final Field<Integer> BUMP_KEY = new Field<>(ValueType.INTEGER, "bump_key");
    static final Field<Boolean> ARCHIVED = new Field<>(ValueType.BOOLEAN, "archived");
    static final Field<Boolean> HIDDEN = new Field<>(ValueType.BOOLEAN, "hidden");
    static final Field<UUID> THREAD = new Field<>(ValueType.IDENTIFIER, "thread", THREADS);
    static final Field<Integer> NUMBER = new Field<>(ValueType.INTEGER, "number");
    static final Field<String> BODY = new Field<>(ValueType.STRING, "body");
    static final Field<String> IP = new Field<>(ValueType.STRING, "ip");
    static final Field<String> IMAGE = new Field<>(ValueType.STRING, "image");
    static final Field<String> THUMBNAIL = new Field<>(ValueType.STRING, "thumbnail");
    static final Field<Integer> LAST_NUMBER = new Field<>(ValueType.INTEGER, "last_number");

    private final Database database;

    private BoardData(Database database) {
        this.database = database;
    }

    static BoardData open(Path path) throws IOException {
        Files.createDirectories(path.toAbsolutePath().getParent());
        final Connection connection;
        try {
            connection = DriverManager.getConnection("jdbc:sqlite:" + path);
        } catch (SQLException failure) {
            throw new PersistenceException("Cannot open SQLite database " + path, failure);
        }
        try {
            // Keep the connection handle so failures during Widgets initialization can close it.
            final JdbcPersistence persistence = new JdbcPersistence(connection, new SqliteDialect());
            final Database database = Database.builder().persistence(persistence)
                    .store(THREADS, Schema.of(BOARD, TITLE, FIRST_NUMBER, REPLIES, BUMP_KEY, ARCHIVED, HIDDEN))
                    .store(MESSAGES, Schema.of(THREAD, NUMBER, BODY, IP, IMAGE, THUMBNAIL, HIDDEN))
                    .store(SEQUENCE, Schema.of(LAST_NUMBER))
                    .store(BLOCKS, Schema.of(IP))
                    .build();
            return new BoardData(database);
        } catch (RuntimeException | Error failure) {
            try {
                connection.close();
            } catch (SQLException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    Store store(String name) {
        return database.getStore(name);
    }

    Database database() {
        return database;
    }

    LiveRecordSet threads(String boardCode) {
        return store(THREADS).query(Query.where(BOARD.is(boardCode))
                .orderBy(BUMP_KEY.descending()).thenBy(FIRST_NUMBER.descending()));
    }

    LiveRecordSet messages(UUID threadId) {
        return store(MESSAGES).query(Query.where(THREAD.is(threadId)).orderBy(NUMBER.ascending()));
    }

    @Override
    public void close() {
        database.close();
    }
}
