/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.Page;
import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.common.Listener;
import com.kniazkov.widgets.view.HeadingLevel;
import com.kniazkov.widgets.view.Link;
import com.kniazkov.widgets.view.Panel;
import com.kniazkov.widgets.view.RootWidget;
import com.kniazkov.widgets.view.Section;
import com.kniazkov.widgets.view.TextWidget;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/** Direct thread page using the same role-filtered records and message blocks as the board. */
final class ThreadPage implements Page {
    static final String ROUTE = "_thread";
    private final Configuration configuration;
    private final ResourceBundle texts;
    private final Visibility visibility;
    private final MessageReferences references;
    private final ExecutorService updates;

    ThreadPage(Configuration configuration, ResourceBundle texts, Visibility visibility,
               MessageReferences references, ExecutorService updates) {
        this.configuration = configuration;
        this.texts = texts;
        this.visibility = visibility;
        this.references = references;
        this.updates = updates;
    }

    @Override
    public void create(RootWidget root, PageContext context) {
        final String code = context.parameters.getOrDefault("board", "");
        final BoardConfiguration board = configuration.boards().stream()
                .filter(row -> row.code().equals(code)).findFirst().orElse(null);
        final UUID id = parseId(context.parameters);
        final Link back = board == null ? new Link(texts.getString("home"), "/")
                : new Link(texts.getString("thread.back") + " " + board.title(), board.route());
        root.add(new Section(back));
        if (board == null || id == null) {
            root.add(new Section(new TextWidget(texts.getString("thread.missing"))));
            return;
        }
        final Consumer<Runnable> schedule = action -> {
            try {
                // The DB dispatcher must not wait for a root lock while notifying subscriptions.
                updates.execute(() -> root.execute(action));
            } catch (RejectedExecutionException ignored) {
                // The app has already started closing.
            }
        };
        final var data = visibility.openThread(context, board.code(), id, schedule);
        final var view = new ThreadView(context, schedule);
        root.add(view);
        final Listener<Visibility.ThreadView> listener = view::apply;
        view.apply(data.getData());
        data.addListener(listener);
        root.onClose(() -> {
            data.removeListener(listener);
            data.close();
        });
    }

    private static UUID parseId(Map<String, String> parameters) {
        final String value = parameters.getOrDefault("thread", "");
        if (value.length() != 36) {
            return null;
        }
        try {
            final UUID id = UUID.fromString(value);
            return value.equals(id.toString()) ? id : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private final class ThreadView extends Panel {
        private final PageContext context;
        private final Consumer<Runnable> schedule;
        private final TextWidget heading = new TextWidget("");
        private final Panel first = new Panel();
        private final Panel replies = new Panel();
        private final Panel form = new Panel();
        private final Map<Integer, MessageSlot> replyWidgets = new HashMap<>();
        private MessageSlot start;
        private boolean visible;

        ThreadView(PageContext context, Consumer<Runnable> schedule) {
            this.context = context;
            this.schedule = schedule;
            heading.setHeadingLevel(HeadingLevel.H1);
            add(new Section(heading));
            add(first);
            add(replies);
            // The future response form lives outside the keyed reply list.
            add(form);
        }

        void apply(Visibility.ThreadView snapshot) {
            if (!(snapshot instanceof Visibility.VisibleThread thread)) {
                if (visible) {
                    replies.setFollowPageTail(false);
                    if (start != null) {
                        start.widget().dispose();
                        start = null;
                    }
                    replyWidgets.values().forEach(reply -> reply.widget().dispose());
                    replyWidgets.clear();
                    form.hide();
                    visible = false;
                }
                heading.setText(texts.getString(snapshot == Visibility.Unavailable.HIDDEN
                        ? "thread.hidden" : "thread.missing"));
                return;
            }
            heading.setText(thread.summary().title());
            final List<Visibility.MessageView> messages = thread.messages();
            final Visibility.MessageView opener = messages.isEmpty() ? null : messages.getFirst();
            if (opener != null && opener.number() == thread.summary().firstNumber()) {
                if (start == null) {
                    start = createMessage(opener);
                    first.add(start.widget());
                } else {
                    start.state().setData(opener);
                }
            }
            reconcile(opener != null && opener.number() == thread.summary().firstNumber()
                    ? messages.subList(1, messages.size()) : messages);
            if (!visible) {
                visible = true;
                form.show();
                // Only future append operations follow the tail, never the first paint or a restore.
                replies.setFollowPageTail(true);
            }
        }

        private void reconcile(List<Visibility.MessageView> messages) {
            final var present = new HashSet<Integer>();
            for (Visibility.MessageView row : messages) {
                present.add(row.number());
            }
            replyWidgets.entrySet().removeIf(entry -> {
                if (present.contains(entry.getKey())) {
                    return false;
                }
                entry.getValue().widget().dispose();
                return true;
            });
            for (int position = 0; position < messages.size(); position++) {
                final var row = messages.get(position);
                final var slot = replyWidgets.get(row.number());
                if (slot != null) {
                    // Numbers and their relative order never change; edits retain the existing DOM.
                    slot.state().setData(row);
                } else {
                    final var created = createMessage(row);
                    replyWidgets.put(row.number(), created);
                    if (position == replies.getChildCount()) {
                        replies.add(created.widget());
                    } else {
                        replies.insert(position, created.widget());
                    }
                }
            }
        }

        private MessageSlot createMessage(Visibility.MessageView row) {
            final var state = new MessageBlock.State(row);
            return new MessageSlot(state, new MessageBlock(state, texts, references, context, schedule));
        }
    }

    private record MessageSlot(MessageBlock.State state, MessageBlock widget) { }
}
