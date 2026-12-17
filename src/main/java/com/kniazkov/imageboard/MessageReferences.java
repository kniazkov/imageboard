/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.db.DataRecord;
import com.kniazkov.widgets.db.LiveRecordSet;
import com.kniazkov.widgets.db.Subscription;
import com.kniazkov.widgets.db.query.Query;
import com.kniazkov.widgets.model.ReadOnlyModel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** Server-owned reference index; only role-filtered links and text leave this service. */
final class MessageReferences implements AutoCloseable {
    private final Moderation moderation;
    private final LiveRecordSet threads;
    private final LiveRecordSet messages;
    private final List<ReferenceModel> observers = new CopyOnWriteArrayList<>();
    private final Subscription threadSubscription;
    private final Subscription messageSubscription;
    private volatile Index index = new Index(Map.of(), Map.of(), Map.of());
    private volatile boolean closed;

    MessageReferences(BoardData data, Moderation moderation) {
        this.moderation = moderation;
        threads = data.store(BoardData.THREADS).query(Query.all());
        messages = data.store(BoardData.MESSAGES).query(Query.all());
        threadSubscription = threads.subscribeSnapshots(rows -> refresh());
        try {
            messageSubscription = messages.subscribeSnapshots(rows -> refresh());
        } catch (RuntimeException | Error failure) {
            threadSubscription.close();
            throw failure;
        }
    }

    Optional<Display> display(PageContext context, int number) {
        final Index snapshot = index;
        final boolean privileged = moderation.isModerator(context);
        final Entry entry = snapshot.messages().get(number);
        if (!readable(snapshot, entry, privileged)) {
            return Optional.empty();
        }
        final String text = entry.markup().render(target -> {
            final Entry destination = snapshot.messages().get(target);
            return readable(snapshot, destination, privileged) ? address(snapshot, destination) : null;
        });
        final List<Link> incoming = snapshot.incoming().getOrDefault(number, List.of()).stream()
                .map(snapshot.messages()::get)
                .filter(row -> readable(snapshot, row, privileged))
                .map(row -> new Link(row.number(), address(snapshot, row))).toList();
        return Optional.of(new Display(text, incoming));
    }

    ReferenceModel open(PageContext context, int number, Consumer<Runnable> schedule) {
        if (closed) {
            throw new IllegalStateException("Message references are closed");
        }
        final var view = new ReferenceModel(context, number, schedule);
        observers.add(view);
        // Re-read after attaching; a commit concurrent with registration still reaches this model.
        view.update();
        return view;
    }

    private void refresh() {
        if (closed) {
            return;
        }
        final Index prior = index;
        final var parents = new HashMap<UUID, Parent>();
        for (DataRecord row : threads.getRecords()) {
            parents.put(row.getId(), new Parent(row.model(BoardData.BOARD).getData(), row.model(BoardData.HIDDEN).getData()));
        }
        final var entries = new HashMap<Integer, Entry>();
        for (DataRecord row : messages.getRecords()) {
            final int number = row.model(BoardData.NUMBER).getData();
            final String body = row.model(BoardData.BODY).getData();
            final Entry old = prior.messages().get(number);
            // Hiding, viewing and replacing a neighboring record do not reparse a message.
            final MessageMarkup.Parsed parsed = old != null && old.body().equals(body) ? old.markup() : MessageMarkup.parse(body);
            entries.put(number, new Entry(number, row.model(BoardData.THREAD).getData(),
                    row.model(BoardData.HIDDEN).getData(), body, parsed));
        }
        if (parents.equals(prior.parents()) && entries.equals(prior.messages())) {
            return;
        }
        final var incoming = new HashMap<Integer, List<Integer>>();
        entries.values().forEach(entry -> entry.markup().targets().forEach(target -> incoming
                .computeIfAbsent(target, key -> new ArrayList<>()).add(entry.number())));
        incoming.replaceAll((target, sources) -> sources.stream().sorted().toList());
        // Both stores are installed by one DB commit before either observer sees the new index.
        index = new Index(Map.copyOf(parents), Map.copyOf(entries), Map.copyOf(incoming));
        observers.forEach(ReferenceModel::offer);
    }

    private static boolean readable(Index source, Entry entry, boolean moderator) {
        if (entry == null) {
            return false;
        }
        final Parent parent = source.parents().get(entry.thread());
        return parent != null && (moderator || (!parent.hidden() && !entry.hidden()));
    }

    private static String address(Index source, Entry entry) {
        return threadAddress(source.parents().get(entry.thread()).board(), entry.thread(), entry.number());
    }

    static String threadAddress(String board, UUID thread, int number) {
        // Board codes are already restricted to one safe URL segment by Configuration.
        return "/" + ThreadPage.ROUTE + "?board=" + board + "&thread=" + thread + "&message=" + number;
    }

    @Override
    public void close() {
        closed = true;
        threadSubscription.close();
        messageSubscription.close();
        observers.forEach(ReferenceModel::close);
        index = new Index(Map.of(), Map.of(), Map.of());
    }

    record Display(String markdown, List<Link> incoming) { }

    record Link(int number, String address) { }

    private record Parent(String board, boolean hidden) { }

    private record Entry(int number, UUID thread, boolean hidden, String body, MessageMarkup.Parsed markup) { }

    private record Index(Map<UUID, Parent> parents, Map<Integer, Entry> messages, Map<Integer, List<Integer>> incoming) { }

    final class ReferenceModel extends ReadOnlyModel<Optional<Display>> implements AutoCloseable {
        private final PageContext context;
        private final int number;
        private final Consumer<Runnable> schedule;
        private volatile Optional<Display> value = Optional.empty();
        private volatile boolean detached;

        private ReferenceModel(PageContext context, int number, Consumer<Runnable> schedule) {
            this.context = context;
            this.number = number;
            this.schedule = schedule;
        }

        private void offer() {
            if (!detached) {
                schedule.accept(this::update);
            }
        }

        private void update() {
            if (!detached) {
                final Optional<Display> latest = display(context, number);
                if (!latest.equals(value)) {
                    value = latest;
                    notifyListeners(latest);
                }
            }
        }

        @Override
        public boolean isValid() {
            return true;
        }

        @Override
        public Optional<Display> getData() {
            return value;
        }

        @Override
        public void close() {
            detached = true;
            observers.remove(this);
        }
    }
}
