/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.db.ConflictException;
import com.kniazkov.widgets.db.DataRecord;
import com.kniazkov.widgets.db.Draft;
import com.kniazkov.widgets.db.persistence.PersistenceException;
import com.kniazkov.widgets.db.persistence.RecoveryRequiredException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Server-side publications; each browser form owns a confirmation for its current submission. */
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
        board(board);
        return new Confirmation(context, board);
    }

    ReplyConfirmation prepareReply(PageContext context, UUID threadId) {
        readableThread(context, threadId);
        return new ReplyConfirmation(context, threadId);
    }

    private BoardConfiguration board(String code) {
        return configuration.boards().stream().filter(entry -> entry.code().equals(code)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown board"));
    }

    private DataRecord readableThread(PageContext context, UUID id) {
        final DataRecord record = data.store(BoardData.THREADS).getRecord(Objects.requireNonNull(id));
        if (!moderation.canRead(context, record)) {
            throw new IllegalArgumentException("Thread is not available");
        }
        board(record.model(BoardData.BOARD).getData());
        return record;
    }

    static void validateText(String value, int limit, boolean required) {
        if (value == null || (required && value.isBlank()) || value.codePointCount(0, value.length()) > limit) {
            throw new IllegalArgumentException("Invalid publication text");
        }
    }

    // Both paths read and update the global counter under the same service monitor.
    // Database callbacks must not acquire it; they already execute on the dispatcher.
    private synchronized Published create(Attempt attempt, String board, String title, String body,
                                          List<AttachmentImages.Copies> uploads) throws IOException {
        final Published previous = attempt.previous();
        if (previous != null) {
            return previous;
        }
        validateText(title, configuration.text().maxTitleChars(), true);
        validateText(body, configuration.text().maxMessageChars(), true);
        final AttachmentImages.Copies copies = attachment(uploads, true);
        final Draft sequence = nextNumber();
        final int number = sequence.model(BoardData.LAST_NUMBER).getData();
        final Draft thread = data.store(BoardData.THREADS).createDraft();
        thread.model(BoardData.BOARD).setData(board);
        thread.model(BoardData.TITLE).setData(title);
        thread.model(BoardData.FIRST_NUMBER).setData(number);
        thread.model(BoardData.REPLIES).setData(0);
        thread.model(BoardData.BUMP_KEY).setData(number);
        return commit(attempt, thread, sequence, number, body, copies, () -> { });
    }

    private synchronized Published reply(Attempt attempt, UUID threadId, String text,
                                         List<AttachmentImages.Copies> uploads) throws IOException {
        final Published previous = attempt.previous();
        if (previous != null) {
            return previous;
        }
        final String body = text == null ? "" : text;
        validateText(body, configuration.text().maxMessageChars(), false);
        final AttachmentImages.Copies copies = attachment(uploads, false);
        if (body.isBlank() && copies == null) {
            throw new IllegalArgumentException("A reply needs text or an attachment");
        }
        final DataRecord parent = readableThread(attempt.context, threadId);
        final BoardConfiguration board = board(parent.model(BoardData.BOARD).getData());
        final Draft thread = parent.edit();
        final int replies = Math.incrementExact(thread.model(BoardData.REPLIES).getData());
        final Draft sequence = nextNumber();
        final int number = sequence.model(BoardData.LAST_NUMBER).getData();
        thread.model(BoardData.REPLIES).setData(replies);
        // Capacity only affects the display. An older thread can return by moving to the front.
        if (replies <= board.bumpLimit()) {
            thread.model(BoardData.BUMP_KEY).setData(number);
        }
        return commit(attempt, thread, sequence, number, body, copies,
                () -> readableThread(attempt.context, threadId));
    }

    private static AttachmentImages.Copies attachment(List<AttachmentImages.Copies> uploads, boolean required) {
        if (uploads.isEmpty() && !required) {
            return null;
        }
        if (uploads.size() != 1 || uploads.getFirst() == null) {
            throw new IllegalArgumentException("Expected one finished attachment");
        }
        return uploads.getFirst();
    }

    private Published commit(Attempt attempt, Draft thread, Draft sequence, int number, String body,
                             AttachmentImages.Copies copies, Runnable validation) throws IOException {
        final Draft message = data.store(BoardData.MESSAGES).createDraft();
        message.model(BoardData.THREAD).setData(thread.getId());
        message.model(BoardData.NUMBER).setData(number);
        message.model(BoardData.BODY).setData(body);
        if (copies != null) {
            message.model(BoardData.IMAGE).setData(copies.main().key());
            message.model(BoardData.THUMBNAIL).setData(copies.thumbnail().key());
        }
        try {
            moderation.commitPublication(attempt.context, message, List.of(thread, sequence), () -> {
                validation.run();
                if (copies != null) {
                    // The bundle is immutable to the app; still check it immediately before persistence.
                    try {
                        images.verify(copies);
                    } catch (IOException failure) {
                        throw new UncheckedIOException(failure);
                    }
                }
            });
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        } catch (SecurityException | IllegalArgumentException | ConflictException | PersistenceException failure) {
            // Business validation and a confirmed storage rollback are safe to retry.
            throw failure;
        } catch (RuntimeException | Error failure) {
            // An indeterminate commit could already reference these files.
            if (copies != null) {
                copies.retain();
            }
            // Persisting may have succeeded. Retire this confirmation rather than allocating another number.
            attempt.uncertain = failure instanceof RecoveryRequiredException recovery ? recovery
                    : new RecoveryRequiredException("Outcome unknown for message " + number, failure);
            throw attempt.uncertain;
        }
        if (copies != null) {
            copies.retain();
        }
        attempt.published = new Published(thread.getId(), number);
        return attempt.published;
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

    private static class Attempt {
        private final PageContext context;
        private RecoveryRequiredException uncertain;
        private Published published;

        Attempt(PageContext context) {
            this.context = Objects.requireNonNull(context);
        }

        Published previous() {
            if (uncertain != null) {
                throw uncertain;
            }
            return published;
        }
    }

    final class Confirmation extends Attempt {
        private final String board;

        private Confirmation(PageContext context, String board) {
            super(context);
            this.board = board;
        }

        Published publish(String title, String body, List<AttachmentImages.Copies> attachments) throws IOException {
            return create(this, board, title, body, attachments);
        }
    }

    final class ReplyConfirmation extends Attempt {
        private final UUID thread;

        private ReplyConfirmation(PageContext context, UUID thread) {
            super(context);
            this.thread = thread;
        }

        Published publish(String body, List<AttachmentImages.Copies> attachments) throws IOException {
            return reply(this, thread, body, attachments);
        }
    }

    record Published(UUID threadId, int number) { }
}
