/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.db.Draft;
import com.kniazkov.widgets.db.persistence.PersistenceException;
import com.kniazkov.widgets.db.persistence.RecoveryRequiredException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Server-side thread submission; the browser form owns one confirmation per attempt. */
final class ThreadPublication {
    private final Configuration configuration;
    private final BoardData data;
    private final Moderation moderation;
    private final AttachmentImages images;

    ThreadPublication(Configuration configuration, BoardData data, Moderation moderation) {
        this.configuration = configuration;
        this.data = data;
        this.moderation = moderation;
        this.images = new AttachmentImages(configuration);
    }

    AttachmentImages images() {
        return images;
    }

    Confirmation prepare(PageContext context, String board) {
        if (configuration.boards().stream().noneMatch(entry -> entry.code().equals(board))) {
            throw new IllegalArgumentException("Unknown board");
        }
        return new Confirmation(Objects.requireNonNull(context), board);
    }

    static void validateText(String value, int limit, boolean required) {
        if (value == null || (required && value.isBlank()) || value.codePointCount(0, value.length()) > limit) {
            throw new IllegalArgumentException("Invalid publication text");
        }
    }

    // All publications must allocate and commit under this same service monitor.
    // No database callback acquires it; callbacks can observe the committed batch but cannot publish.
    private synchronized Published create(Confirmation confirmation, String title, String body,
                                          List<AttachmentImages.Copies> uploads) throws IOException {
        if (confirmation.uncertain != null) {
            throw confirmation.uncertain;
        }
        if (confirmation.published != null) {
            return confirmation.published;
        }
        validateText(title, configuration.text().maxTitleChars(), true);
        validateText(body, configuration.text().maxMessageChars(), true);
        if (uploads.size() != 1 || uploads.getFirst() == null) {
            throw new IllegalArgumentException("One finished attachment is required");
        }
        final AttachmentImages.Copies copies = uploads.getFirst();
        final Draft sequence = nextNumber();
        final int number = sequence.model(BoardData.LAST_NUMBER).getData();
        final Draft thread = data.store(BoardData.THREADS).createDraft();
        final Draft message = data.store(BoardData.MESSAGES).createDraft();
        thread.model(BoardData.BOARD).setData(confirmation.board);
        thread.model(BoardData.TITLE).setData(title);
        thread.model(BoardData.FIRST_NUMBER).setData(number);
        thread.model(BoardData.REPLIES).setData(0);
        thread.model(BoardData.BUMP_KEY).setData(number);
        message.model(BoardData.THREAD).setData(thread.getId());
        message.model(BoardData.NUMBER).setData(number);
        message.model(BoardData.BODY).setData(body);
        message.model(BoardData.IMAGE).setData(copies.main().key());
        message.model(BoardData.THUMBNAIL).setData(copies.thumbnail().key());
        try {
            // A prepared bundle is immutable to the app; still check it immediately before persistence.
            moderation.commitPublication(confirmation.context, message, List.of(thread, sequence), () -> {
                try {
                    images.verify(copies);
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            });
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        } catch (SecurityException | PersistenceException failure) {
            // Widgets reports a known rollback as PersistenceException, not RecoveryRequiredException.
            throw failure;
        } catch (RuntimeException | Error failure) {
            // The thread may be durable, for example if the result was lost after commit.
            // Retire this confirmation rather than allocating another number on a repeated send.
            confirmation.uncertain = failure instanceof RecoveryRequiredException recovery ? recovery
                    : new RecoveryRequiredException("Outcome unknown for thread " + thread.getId(), failure);
            throw confirmation.uncertain;
        }
        confirmation.published = new Published(thread.getId(), number);
        return confirmation.published;
    }

    /**
     * Stages the next global number. The caller must commit it together with the message while
     * holding the publication service monitor, or discard the draft on failure.
     */
    private Draft nextNumber() {
        final var records = data.store(BoardData.SEQUENCE).getRecords();
        if (records.size() > 1) {
            throw new IllegalStateException("Multiple global message counters");
        }
        final Draft draft = records.isEmpty() ? data.store(BoardData.SEQUENCE).createDraft()
                : records.getFirst().edit();
        final int previous = records.isEmpty() ? 0 : records.getFirst().model(BoardData.LAST_NUMBER).getData();
        draft.model(BoardData.LAST_NUMBER).setData(Math.incrementExact(previous));
        return draft;
    }

    final class Confirmation {
        private final PageContext context;
        private final String board;
        private RecoveryRequiredException uncertain;
        private Published published;

        private Confirmation(PageContext context, String board) {
            this.context = context;
            this.board = board;
        }

        Published publish(String title, String body, List<AttachmentImages.Copies> attachments) throws IOException {
            return create(this, title, body, attachments);
        }
    }

    record Published(UUID threadId, int number) { }
}
