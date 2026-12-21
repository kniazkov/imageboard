/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.db.DataRecord;
import com.kniazkov.widgets.db.Draft;
import com.kniazkov.widgets.db.Subscription;
import com.kniazkov.widgets.db.query.Query;
import com.kniazkov.widgets.model.ReadOnlyModel;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/** Server-owned posting and moderator policy, shared by every board. */
final class Moderation {
    private final BoardData data;
    private final String moderator;

    Moderation(BoardData data, InetAddress moderator) {
        this.data = data;
        this.moderator = key(moderator);
    }

    boolean isModerator(PageContext context) {
        return peer(context).map(Moderation::key).filter(moderator::equals).isPresent();
    }

    /**
     * Resolve the author from a canonical persisted message, never from form input.
     * Serializing the read/change pair makes repeated requests idempotent.
     */
    synchronized void setBlocked(PageContext context, UUID messageId, boolean blocked) {
        if (!isModerator(context)) {
            throw new SecurityException("Moderator required");
        }
        final DataRecord message = data.store(BoardData.MESSAGES).getRecord(messageId);
        if (message == null) {
            throw new IllegalArgumentException("Unknown message");
        }
        final String ip = key(Configuration.address(message.model(BoardData.IP).getData(), "author IP"));
        final List<DataRecord> existing = data.store(BoardData.BLOCKS).getRecords().stream()
                .filter(row -> ip.equals(row.model(BoardData.IP).getData())).toList();
        if (blocked && existing.isEmpty()) {
            final Draft ban = data.store(BoardData.BLOCKS).createDraft();
            ban.model(BoardData.IP).setData(ip);
            data.database().commit(List.of(ban), List.of(), () -> requireModerator(context));
        } else if (!blocked && !existing.isEmpty()) {
            data.database().commit(List.of(), existing, () -> requireModerator(context));
        }
    }

    void setThreadHidden(PageContext context, UUID thread, boolean hidden) {
        setHidden(context, BoardData.THREADS, thread, hidden);
    }

    void setMessageHidden(PageContext context, UUID message, boolean hidden) {
        setHidden(context, BoardData.MESSAGES, message, hidden);
    }

    private void setHidden(PageContext context, String store, UUID id, boolean hidden) {
        requireModerator(context);
        final DataRecord record = data.store(store).getRecord(id);
        if (record == null) {
            throw new IllegalArgumentException("Unknown moderation target");
        }
        final Draft draft = record.edit();
        if (draft.model(BoardData.HIDDEN).getData() == hidden) {
            // Authorize repeated commands without changing the revision or notifying readers.
            draft.cancel();
            return;
        }
        draft.model(BoardData.HIDDEN).setData(hidden);
        data.database().commit(List.of(draft), List.of(), () -> requireModerator(context));
    }

    boolean canRead(PageContext context, DataRecord record) {
        return record != null && (!record.model(BoardData.HIDDEN).getData() || isModerator(context));
    }

    private void requireModerator(PageContext context) {
        if (!isModerator(context)) {
            throw new SecurityException("Moderator required");
        }
    }

    List<DataRecord> commitPublication(PageContext context, Draft message, List<? extends Draft> related) {
        return commitPublication(context, message, related, () -> { });
    }

    List<DataRecord> commitPublication(PageContext context, Draft message,
                                       List<? extends Draft> related, Runnable validation) {
        final String ip = peer(context).map(Moderation::key)
                .orElseThrow(() -> new SecurityException("Peer address required"));
        // Assign the server's peer independently of anything present in the form.
        message.model(BoardData.IP).setData(ip);
        final var drafts = new ArrayList<Draft>(related);
        drafts.add(message);
        // The form is only a hint: the dispatcher checks the latest policy atomically with the write.
        return data.database().commit(drafts, List.of(), () -> {
            if (isBlocked(ip)) {
                throw new SecurityException("Posting blocked");
            }
            validation.run();
        });
    }

    Publication open(PageContext context, Consumer<Runnable> schedule) {
        return openAddress(peer(context).map(Moderation::key).orElse(null), schedule);
    }

    Publication openAuthor(PageContext context, UUID messageId, Consumer<Runnable> schedule) {
        requireModerator(context);
        final DataRecord message = data.store(BoardData.MESSAGES).getRecord(messageId);
        if (message == null) {
            throw new IllegalArgumentException("Unknown moderation target");
        }
        // Both readers' forms and moderator labels observe the same canonical address policy.
        return openAddress(key(Configuration.address(message.model(BoardData.IP).getData(), "author IP")), schedule);
    }

    private Publication openAddress(String ip, Consumer<Runnable> schedule) {
        final Publication publication = new Publication(ip != null && !isBlocked(ip));
        if (ip != null) {
            publication.subscription = data.store(BoardData.BLOCKS).query(Query.where(BoardData.IP.is(ip)))
                    .subscribeSnapshots(rows -> schedule.accept(() -> publication.update(rows.isEmpty())));
        }
        return publication;
    }

    boolean canPublish(PageContext context) {
        return peer(context).map(Moderation::key).filter(ip -> !isBlocked(ip)).isPresent();
    }

    private boolean isBlocked(String ip) {
        return data.store(BoardData.BLOCKS).getRecords().stream()
                .anyMatch(row -> ip.equals(row.model(BoardData.IP).getData()));
    }

    private static String key(InetAddress address) {
        try {
            // Use raw bytes: no DNS or IPv6 scope, and normalize mapped IPv4.
            return InetAddress.getByAddress(address.getAddress()).getHostAddress();
        } catch (UnknownHostException failure) {
            throw new IllegalArgumentException("Invalid peer address", failure);
        }
    }

    private static Optional<InetAddress> peer(PageContext context) {
        if (context.tabContext != null && !context.tabContext.isActive()) {
            return Optional.empty();
        }
        return context.getRemoteAddress();
    }

    /** Page-owned read-only model. Updates are scheduled in the page context. */
    static final class Publication extends ReadOnlyModel<Boolean> implements AutoCloseable {
        private volatile boolean allowed;
        private volatile boolean closed;
        private Subscription subscription;

        Publication(boolean allowed) {
            this.allowed = allowed;
        }

        @Override
        public boolean isValid() {
            return true;
        }

        @Override
        public Boolean getData() {
            return allowed;
        }

        private void update(boolean value) {
            if (!closed && value != allowed) {
                allowed = value;
                notifyListeners(value);
            }
        }

        @Override
        public void close() {
            closed = true;
            if (subscription != null) {
                subscription.close();
            }
        }
    }
}
