/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.common.Listener;
import com.kniazkov.widgets.view.Button;
import com.kniazkov.widgets.view.Link;
import com.kniazkov.widgets.view.Panel;
import com.kniazkov.widgets.view.Section;
import com.kniazkov.widgets.view.TextWidget;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** Page-owned board viewport; changing a page's limit does not reset its cards or other widgets. */
final class BoardOverview extends Panel {
    private final Visibility visibility;
    private final MessageReferences references;
    private final BoardConfiguration board;
    private final PageContext context;
    private final ResourceBundle texts;
    private final Consumer<Runnable> schedule;
    private final int step;
    private final Moderation moderation;
    private final Panel cards = new Panel();
    private final Map<UUID, ThreadCard> byId = new HashMap<>();
    private final Button more;
    private final Section controls;
    private final Listener<Visibility.BoardPage> listener = this::apply;
    private Visibility.BoardFeed feed;
    private int pageLimit;

    BoardOverview(Visibility visibility, MessageReferences references, BoardConfiguration board, PageContext context,
                  ResourceBundle texts, int step, Consumer<Runnable> schedule) {
        this(visibility, references, board, context, texts, step, schedule, null);
    }

    BoardOverview(Visibility visibility, MessageReferences references, BoardConfiguration board, PageContext context,
                  ResourceBundle texts, int step, Consumer<Runnable> schedule, Moderation moderation) {
        this.visibility = visibility;
        this.moderation = moderation;
        this.references = references;
        this.board = board;
        this.context = context;
        this.texts = texts;
        this.schedule = schedule;
        this.step = step;
        more = new Button(texts.getString("board.more"));
        controls = new Section(more);
        add(cards);
        add(controls);
        more.onClick(event -> showMore());
        changeLimit(Math.min(step, board.capacity()));
        onRetire(this::unbind);
    }

    void showMore() {
        if (feed.getData().hasMore()) {
            changeLimit(pageLimit + Math.min(step, board.capacity() - pageLimit));
        }
    }

    private void changeLimit(int nextLimit) {
        final var next = visibility.openBoardFeed(context, board, nextLimit, schedule);
        // Keep the viewport and widgets. Only replace this page's capped data subscription.
        unbind();
        pageLimit = nextLimit;
        feed = next;
        feed.addListener(listener);
        apply(feed.getData());
    }

    private void unbind() {
        if (feed != null) {
            feed.removeListener(listener);
            feed.close();
            feed = null;
        }
    }

    private void apply(Visibility.BoardPage page) {
        final var wanted = page.threads().stream().map(row -> row.thread().id()).collect(Collectors.toSet());
        byId.entrySet().removeIf(entry -> {
            if (wanted.contains(entry.getKey())) {
                return false;
            }
            entry.getValue().dispose();
            return true;
        });
        for (int index = 0; index < page.threads().size(); index++) {
            final var preview = page.threads().get(index);
            final UUID id = preview.thread().id();
            var card = byId.get(id);
            if (card == null) {
                card = new ThreadCard(preview.thread());
                byId.put(id, card);
                cards.insert(index, card);
            } else if (cards.getChild(index) != card) {
                int previous = index + 1;
                while (cards.getChild(previous) != card) {
                    previous++;
                }
                // Move the existing subtree instead of recreating Markdown, images or listeners.
                cards.move(previous, index);
            }
            card.apply(preview);
        }
        controls.setHiddenFlag(!page.hasMore());
    }

    private String omissions(int count) {
        final String plural;
        if ("ru".equals(texts.getLocale().getLanguage())) {
            final int teen = count % 100;
            final int digit = count % 10;
            plural = teen >= 11 && teen <= 14 ? "many"
                    : digit == 1 ? "one" : digit >= 2 && digit <= 4 ? "few" : "many";
        } else {
            plural = count == 1 ? "one" : "many";
        }
        return texts.getString("board.omitted." + plural).formatted(count);
    }

    private final class ThreadCard extends Panel {
        private final Link title;
        private final VisibilityControl threadControl;
        private final TextWidget hidden = new TextWidget("");
        private final TextWidget omissions = new TextWidget("");
        private final Section omissionLine = new Section(omissions);
        private final MessageList first = new MessageList(texts, references, context, schedule);
        private final MessageList replies = new MessageList(texts, references, context, schedule);

        ThreadCard(Visibility.ThreadSummary thread) {
            title = new Link(thread.title(), MessageReferences.threadAddress(board.code(), thread.id(), thread.firstNumber()));
            add(PageSpacing.row(8, 8, title, hidden));
            if (moderation != null && moderation.isModerator(context)) {
                threadControl = new VisibilityControl(texts, "thread",
                        value -> moderation.setThreadHidden(context, thread.id(), value));
                add(threadControl);
                first.enableModeration(moderation);
                replies.enableModeration(moderation);
            } else {
                threadControl = null;
            }
            add(first);
            add(omissionLine);
            add(replies);
        }

        void apply(Visibility.ThreadPreview preview) {
            title.setText(preview.thread().title());
            if (threadControl != null) {
                threadControl.setHiddenState(preview.thread().hidden());
            }
            hidden.setText(preview.thread().hidden() ? " · " + texts.getString("thread.hidden") : "");
            first.apply(List.of(preview.first()));
            final int count = preview.omitted();
            omissions.setText(count == 0 ? "" : omissions(count));
            omissionLine.setHiddenFlag(count == 0);
            replies.apply(preview.replies());
        }
    }
}
