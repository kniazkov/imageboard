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
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.BiFunction;

/** Direct thread page using the same role-filtered records and message blocks as the board. */
final class ThreadPage implements Page {
    static final String ROUTE = "_thread";
    private final Configuration configuration;
    private final ResourceBundle texts;
    private final Visibility visibility;
    private final MessageReferences references;
    private final ExecutorService updates;
    private final ThreadPublication publication;
    private final Moderation moderation;
    private final BiFunction<PageContext, Consumer<Runnable>, AttachmentField> attachments;

    ThreadPage(Configuration configuration, ResourceBundle texts, Visibility visibility,
               MessageReferences references, ExecutorService updates, ThreadPublication publication,
               Moderation moderation, BiFunction<PageContext, Consumer<Runnable>, AttachmentField> attachments) {
        this.configuration = configuration;
        this.texts = texts;
        this.visibility = visibility;
        this.references = references;
        this.updates = updates;
        this.publication = publication;
        this.moderation = moderation;
        this.attachments = attachments;
    }

    @Override
    public void create(RootWidget root, PageContext context) {
        final String code = context.parameters.getOrDefault("board", "");
        final BoardConfiguration board = configuration.boards().stream()
                .filter(row -> row.code().equals(code)).findFirst().orElse(null);
        final UUID id = parseId(context.parameters);
        final Link back = board == null ? new Link(texts.getString("home"), "/")
                : new Link(texts.getString("thread.back") + " " + board.title(), board.route());
        final Panel column = PageSpacing.readingColumn(root);
        column.add(PageSpacing.row(0, 12, back));
        if (board == null || id == null) {
            column.add(new Section(new TextWidget(texts.getString("thread.missing"))));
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
        final var view = new ThreadView(root, context, board.code(), id, schedule);
        column.add(view);
        final Listener<Visibility.ThreadView> listener = view::apply;
        view.apply(data.getData());
        // Initial address selects once; live records and history do not reissue a scroll.
        view.highlight(root, parseMessage(context.parameters));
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

    private static int parseMessage(Map<String, String> parameters) {
        final String value = parameters.getOrDefault("message", "");
        try {
            final int number = Integer.parseInt(value);
            return number > 0 && value.equals(Integer.toString(number)) ? number : 0;
        } catch (NumberFormatException invalid) {
            return 0;
        }
    }

    private final class ThreadView extends Panel {
        private final TextWidget heading = new TextWidget("");
        private final MessageList first;
        private final MessageList replies;
        private final Panel form = new Panel();
        private final PageContext context;
        private final RootWidget root;
        private final String board;
        private final UUID id;
        private final Set<Integer> localTargets = new HashSet<>();
        private final Consumer<Runnable> schedule;
        private ReplyForm replyForm;
        private final VisibilityControl threadControl;
        private boolean visible;

        ThreadView(RootWidget root, PageContext context, String board, UUID id, Consumer<Runnable> schedule) {
            this.root = root;
            this.board = board;
            this.context = context;
            this.id = id;
            this.schedule = schedule;
            first = new MessageList(texts, references, context, schedule);
            replies = new MessageList(texts, references, context, schedule);
            heading.setHeadingLevel(HeadingLevel.H1);
            add(PageSpacing.row(0, 12, heading));
            if (moderation.isModerator(context)) {
                first.enableModeration(moderation);
                replies.enableModeration(moderation);
                threadControl = new VisibilityControl(texts, "thread",
                        value -> moderation.setThreadHidden(context, id, value));
                threadControl.hide();
                add(threadControl);
            } else {
                threadControl = null;
            }
            add(first);
            add(replies);
            // The response form lives outside the keyed reply list to keep browser focus and draft state.
            add(form);
        }

        void highlight(RootWidget root, int number) {
            if (visible && number > 0) {
                final MessageBlock opener = first.find(number);
                final MessageBlock target = opener == null ? replies.find(number) : opener;
                if (target != null) {
                    root.scrollIntoView(target, true);
                }
            }
        }

        private void refreshLinks(List<Visibility.MessageView> messages) {
            final Set<Integer> allowed = new HashSet<>();
            for (var message : messages) {
                if (message instanceof Visibility.VisibleMessage visibleMessage && visibleMessage.thread().equals(id)) {
                    allowed.add(message.number());
                }
            }
            // Register only mounted role-visible messages. A placeholder remains a direct route, not a local alias.
            localTargets.removeIf(number -> {
                if (allowed.contains(number)) {
                    return false;
                }
                root.unregisterPageLink(MessageReferences.threadAddress(board, id, number));
                return true;
            });
            for (int number : allowed) {
                if (localTargets.add(number)) {
                    final MessageBlock opener = first.find(number);
                    final MessageBlock target = opener == null ? replies.find(number) : opener;
                    root.registerPageLink(MessageReferences.threadAddress(board, id, number), target, true);
                }
            }
        }

        void apply(Visibility.ThreadView snapshot) {
            if (!(snapshot instanceof Visibility.VisibleThread thread)) {
                if (visible) {
                    refreshLinks(List.of());
                    replies.setFollowPageTail(false);
                    first.apply(List.of());
                    replies.apply(List.of());
                    if (replyForm != null) {
                        replyForm.setThreadVisible(false);
                    }
                    form.hide();
                    visible = false;
                }
                heading.setText(texts.getString(snapshot == Visibility.Unavailable.HIDDEN
                        ? "thread.hidden" : "thread.missing"));
                return;
            }
            if (replyForm == null) {
                replyForm = new ReplyForm(configuration, texts, publication, moderation.open(context, schedule),
                        context, id, attachments.apply(context, schedule));
                form.add(replyForm);
                first.setReplyEditor(replyForm.editor());
                replies.setReplyEditor(replyForm.editor());
            }
            heading.setText(thread.summary().title());
            if (threadControl != null) {
                threadControl.setHiddenState(thread.summary().hidden());
                threadControl.show();
            }
            final List<Visibility.MessageView> messages = thread.messages();
            final Visibility.MessageView opener = messages.isEmpty() ? null : messages.getFirst();
            final boolean hasOpener = opener != null && opener.number() == thread.summary().firstNumber();
            first.apply(hasOpener ? List.of(opener) : List.of());
            replies.apply(hasOpener ? messages.subList(1, messages.size()) : messages);
            refreshLinks(messages);
            if (!visible) {
                visible = true;
                replyForm.setThreadVisible(true);
                form.show();
                // Only future append operations follow the tail, never the first paint or a restore.
                replies.setFollowPageTail(true);
            }
        }

    }
}
