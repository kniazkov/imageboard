/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.db.DataRecord;
import com.kniazkov.widgets.db.Subscription;
import com.kniazkov.widgets.model.ReadOnlyModel;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Server-side projections for board entries, direct threads, references and attachment lookup. */
final class Visibility {
    private final BoardData data;
    private final Moderation moderation;

    Visibility(BoardData data, Moderation moderation) {
        this.data = data;
        this.moderation = moderation;
    }

    Live<List<ThreadSummary>> openBoard(PageContext context, String board, Consumer<Runnable> schedule) {
        final Live<List<ThreadSummary>> result = new Live<>(List.of(), schedule);
        result.subscriptions.add(data.threads(board).subscribeSnapshots(rows -> result.offer(() -> rows.stream()
                .filter(row -> moderation.canRead(context, row)).map(Visibility::summary).toList())));
        result.start();
        return result;
    }

    Live<ThreadView> openThread(PageContext context, String board, UUID id, Consumer<Runnable> schedule) {
        final Live<ThreadView> result = new Live<>(Unavailable.MISSING, schedule);
        final Supplier<ThreadView> read = () -> readThread(context, board, id);
        // Both stores may change in a single transaction. Compare the projected values rather than
        // forwarding two notifications or handing live, unrestricted records to a renderer.
        result.subscriptions.add(data.threads(board).subscribeSnapshots(rows -> result.offer(read)));
        try {
            result.subscriptions.add(data.messages(id).subscribeSnapshots(rows -> result.offer(read)));
        } catch (RuntimeException | Error failure) {
            result.close();
            throw failure;
        }
        result.start();
        return result;
    }

    private ThreadView readThread(PageContext context, String board, UUID id) {
        final DataRecord row = data.store(BoardData.THREADS).getRecord(id);
        if (row == null || !board.equals(row.model(BoardData.BOARD).getData())) {
            return Unavailable.MISSING;
        }
        if (!moderation.canRead(context, row)) {
            return Unavailable.HIDDEN;
        }
        final boolean moderator = moderation.isModerator(context);
        return new VisibleThread(summary(row), data.messages(id).getRecords().stream()
                .map(message -> viewMessage(context, message, moderator)).toList());
    }

    /** For downstream reference/attachment handling; never returns a hidden message body or key. */
    Optional<VisibleMessage> visibleMessage(PageContext context, UUID id) {
        final DataRecord message = data.store(BoardData.MESSAGES).getRecord(id);
        if (!moderation.canRead(context, message)) {
            return Optional.empty();
        }
        final DataRecord parent = data.store(BoardData.THREADS).getRecord(message.model(BoardData.THREAD).getData());
        final VisibleMessage view = content(message, moderation.isModerator(context));
        // Recheck both objects after reading content; a parent or child can have been hidden meanwhile.
        return moderation.canRead(context, parent) && moderation.canRead(context, message)
                ? Optional.of(view) : Optional.empty();
    }

    private MessageView viewMessage(PageContext context, DataRecord row, boolean moderator) {
        if (!moderation.canRead(context, row)) {
            return new HiddenMessage(row.model(BoardData.NUMBER).getData());
        }
        return content(row, moderator);
    }

    private static VisibleMessage content(DataRecord row, boolean moderator) {
        return new VisibleMessage(row.getId(), row.model(BoardData.THREAD).getData(),
                row.model(BoardData.NUMBER).getData(), row.model(BoardData.BODY).getData(),
                row.model(BoardData.IMAGE).getData(), row.model(BoardData.THUMBNAIL).getData(),
                moderator ? Optional.of(row.model(BoardData.IP).getData()) : Optional.empty(),
                row.model(BoardData.HIDDEN).getData());
    }

    private static ThreadSummary summary(DataRecord row) {
        return new ThreadSummary(row.getId(), row.model(BoardData.TITLE).getData(),
                row.model(BoardData.FIRST_NUMBER).getData(), row.model(BoardData.REPLIES).getData(),
                row.model(BoardData.HIDDEN).getData());
    }

    sealed interface ThreadView permits Unavailable, VisibleThread { }

    enum Unavailable implements ThreadView { MISSING, HIDDEN }

    record VisibleThread(ThreadSummary summary, List<MessageView> messages) implements ThreadView { }

    record ThreadSummary(UUID id, String title, int firstNumber, int replies, boolean hidden) { }

    sealed interface MessageView permits HiddenMessage, VisibleMessage {
        int number();
    }

    record HiddenMessage(int number) implements MessageView { }

    record VisibleMessage(UUID id, UUID thread, int number, String body, String image, String thumbnail,
                          Optional<String> authorIp, boolean hidden) implements MessageView { }

    /** Immutable snapshots are projected on the database dispatcher and applied by the page. */
    static final class Live<T> extends ReadOnlyModel<T> implements AutoCloseable {
        private final List<Subscription> subscriptions = new ArrayList<>();
        private final Consumer<Runnable> schedule;
        private volatile T value;
        private volatile T pending;
        private volatile boolean started;
        private volatile boolean closed;

        private Live(T initial, Consumer<Runnable> schedule) {
            value = initial;
            this.schedule = schedule;
        }

        private void offer(Supplier<T> read) {
            if (!closed) {
                pending = read.get();
                if (started) {
                    schedule.accept(this::applyLatest);
                }
            }
        }

        private void start() {
            started = true;
            applyLatest();
        }

        private void applyLatest() {
            // A task already queued before hiding must read the latest projection, not stale content.
            final T next = pending;
            if (!closed && next != null && !next.equals(value)) {
                value = next;
                notifyListeners(next);
            }
        }

        @Override
        public boolean isValid() {
            return true;
        }

        @Override
        public T getData() {
            return value;
        }

        @Override
        public void close() {
            closed = true;
            subscriptions.forEach(Subscription::close);
        }
    }
}
