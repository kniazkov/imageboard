/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.view.Panel;
import com.kniazkov.widgets.view.TextArea;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** Shared keyed message list for both a whole thread and its moving preview window. */
final class MessageList extends Panel {
    private final Map<Integer, Slot> slots = new HashMap<>();
    private final ResourceBundle texts;
    private final MessageReferences references;
    private final PageContext context;
    private final Consumer<Runnable> schedule;
    private TextArea replyEditor;
    private Moderation moderation;

    MessageList(ResourceBundle texts, MessageReferences references, PageContext context, Consumer<Runnable> schedule) {
        this.texts = texts;
        this.references = references;
        this.context = context;
        this.schedule = schedule;
    }

    void setReplyEditor(TextArea editor) {
        replyEditor = editor;
    }

    void enableModeration(Moderation service) {
        if (service.isModerator(context)) {
            moderation = service;
        }
    }

    MessageBlock find(int number) {
        final Slot slot = slots.get(number);
        return slot == null ? null : slot.widget();
    }

    void apply(List<Visibility.MessageView> rows) {
        final var wanted = rows.stream().map(Visibility.MessageView::number).collect(Collectors.toSet());
        slots.entrySet().removeIf(entry -> {
            if (wanted.contains(entry.getKey())) {
                return false;
            }
            // Disposing the message releases its backlinks observer and any open attachment window.
            entry.getValue().widget().dispose();
            return true;
        });
        for (int index = 0; index < rows.size(); index++) {
            final var message = rows.get(index);
            final var present = slots.get(message.number());
            if (present != null) {
                // Both feeds are ordered by global number, so existing widgets stay in relative order.
                present.state().setData(message);
                if (present.control() != null && message instanceof Visibility.VisibleMessage visible) {
                    present.control().setHiddenState(visible.hidden());
                }
            } else {
                final var state = new MessageBlock.State(message);
                final var widget = new MessageBlock(state, texts, references, context, schedule, replyEditor);
                VisibilityControl control = null;
                if (moderation != null && message instanceof Visibility.VisibleMessage visible) {
                    control = new VisibilityControl(texts, "message",
                            value -> moderation.setMessageHidden(context, visible.id(), value));
                    control.setHiddenState(visible.hidden());
                    widget.add(control);
                    widget.enableAuthorBlock(moderation, context, visible, schedule);
                }
                slots.put(message.number(), new Slot(state, widget, control));
                if (index == getChildCount()) {
                    add(widget);
                } else {
                    insert(index, widget);
                }
            }
        }
    }

    private record Slot(MessageBlock.State state, MessageBlock widget, VisibilityControl control) { }
}
