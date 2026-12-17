/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.common.Listener;
import com.kniazkov.widgets.db.DataRecord;
import com.kniazkov.widgets.db.LiveRecordSet;
import com.kniazkov.widgets.db.Subscription;
import com.kniazkov.widgets.model.ReadOnlyModel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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

    BoardFeed openBoardFeed(PageContext context, BoardConfiguration board, int pageLimit,
                            Consumer<Runnable> schedule) {
        if (pageLimit <= 0) {
            throw new IllegalArgumentException("Board page limit must be positive");
        }
        return new BoardFeed(context, board, pageLimit, schedule);
    }

    Live<ThreadView> openThread(PageContext context, String board, UUID id, Consumer<Runnable> schedule) {
        final Live<ThreadView> result = new Live<>(Unavailable.MISSING, schedule);
        final LiveRecordSet messages = data.messages(id);
        final Supplier<ThreadView> read = () -> readThread(context, board, id, messages);
        // Both stores may change in a single transaction. Compare the projected values rather than
        // forwarding two notifications or handing live, unrestricted records to a renderer.
        result.subscriptions.add(data.threads(board).subscribeSnapshots(rows -> result.offer(read)));
        try {
            result.subscriptions.add(messages.subscribeSnapshots(rows -> result.offer(read)));
        } catch (RuntimeException | Error failure) {
            result.close();
            throw failure;
        }
        result.start();
        return result;
    }

    private ThreadView readThread(PageContext context, String board, UUID id, LiveRecordSet messages) {
        final DataRecord row = data.store(BoardData.THREADS).getRecord(id);
        if (row == null || !board.equals(row.model(BoardData.BOARD).getData())) {
            return Unavailable.MISSING;
        }
        if (!moderation.canRead(context, row)) {
            return Unavailable.HIDDEN;
        }
        final boolean moderator = moderation.isModerator(context);
        return new VisibleThread(summary(row), messages.getRecords().stream()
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

    /** One board viewport; only its selected threads have active message queries. */
    final class BoardFeed extends ReadOnlyModel<BoardPage> implements AutoCloseable {
        private final PageContext context;
        private final BoardConfiguration board;
        private final int pageLimit;
        private final Live<BoardPage> result;
        // Widgets keeps weak listeners. Keep the forwarding listener alive for this feed's lifetime.
        private final Listener<BoardPage> forwarding = this::notifyListeners;
        // Modified by the database dispatcher until the board subscription has been closed.
        private final Map<UUID, Messages> watched = new HashMap<>();
        private List<DataRecord> shown = List.of();
        private int total;
        private boolean selecting;
        private final Subscription boardSubscription;

        private BoardFeed(PageContext context, BoardConfiguration board, int pageLimit, Consumer<Runnable> schedule) {
            this.context = context;
            this.board = board;
            this.pageLimit = pageLimit;
            this.result = new Live<>(new BoardPage(List.of(), 0), schedule);
            result.addListener(forwarding);
            try {
                boardSubscription = data.threads(board.code()).subscribeSnapshots(this::select);
            } catch (RuntimeException | Error failure) {
                watched.values().forEach(entry -> entry.subscription().close());
                throw failure;
            }
            result.start();
        }

        private void select(List<DataRecord> ordered) {
            final List<DataRecord> eligible = ordered.stream().filter(row -> moderation.canRead(context, row))
                    .limit(board.capacity()).toList();
            total = eligible.size();
            shown = eligible.subList(0, Math.min(pageLimit, total));
            final var wanted = new HashSet<>(shown.stream().map(DataRecord::getId).toList());
            // The initial message callback runs synchronously. Wait until the full selection is ready.
            selecting = true;
            try {
                watched.entrySet().removeIf(entry -> {
                    if (wanted.contains(entry.getKey())) {
                        return false;
                    }
                    entry.getValue().subscription().close();
                    return true;
                });
                for (UUID id : wanted) {
                    watched.computeIfAbsent(id, key -> {
                        final LiveRecordSet query = data.messages(key);
                        return new Messages(query, query.subscribeSnapshots(rows -> refresh()));
                    });
                }
            } finally {
                selecting = false;
            }
            refresh();
        }

        private void refresh() {
            if (!selecting) {
                result.offer(() -> new BoardPage(shown.stream().map(this::preview).flatMap(Optional::stream).toList(), total));
            }
        }

        private Optional<ThreadPreview> preview(DataRecord thread) {
            if (!moderation.canRead(context, thread)) {
                return Optional.empty();
            }
            final var posts = watched.get(thread.getId()).query().getRecords();
            final int firstNumber = thread.model(BoardData.FIRST_NUMBER).getData();
            // The globally numbered first post precedes each reply in the ascending query.
            if (posts.isEmpty() || posts.getFirst().model(BoardData.NUMBER).getData() != firstNumber) {
                return Optional.empty();
            }
            final boolean moderator = moderation.isModerator(context);
            // Hidden replies still occupy positions. Pick just the tail before projecting content.
            final int tail = Math.max(1, posts.size() - 3);
            return Optional.of(new ThreadPreview(summary(thread), viewMessage(context, posts.getFirst(), moderator),
                    posts.subList(tail, posts.size()).stream().map(row -> viewMessage(context, row, moderator)).toList(),
                    tail - 1));
        }

        @Override
        public BoardPage getData() {
            return result.getData();
        }

        @Override
        public boolean isValid() {
            return true;
        }

        @Override
        public void close() {
            result.removeListener(forwarding);
            result.close();
            // Stop additions before closing the current set of per-thread subscriptions.
            boardSubscription.close();
            watched.values().forEach(entry -> entry.subscription().close());
            watched.clear();
            shown = List.of();
        }
    }

    private record Messages(LiveRecordSet query, Subscription subscription) { }

    record BoardPage(List<ThreadPreview> threads, int total) {
        BoardPage {
            threads = List.copyOf(threads);
        }

        boolean hasMore() {
            return threads.size() < total;
        }
    }

    record ThreadPreview(ThreadSummary thread, MessageView first, List<MessageView> replies, int omitted) {
        ThreadPreview {
            replies = List.copyOf(replies);
        }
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
