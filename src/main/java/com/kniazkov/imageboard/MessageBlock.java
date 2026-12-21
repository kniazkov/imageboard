/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.client.EditSelection;
import com.kniazkov.widgets.view.TextArea;
import com.kniazkov.widgets.view.Link;
import com.kniazkov.widgets.common.BorderStyle;
import com.kniazkov.widgets.common.BoxSizing;
import com.kniazkov.widgets.common.Color;
import com.kniazkov.widgets.common.Listener;
import com.kniazkov.widgets.model.DefaultModel;
import com.kniazkov.widgets.view.ActiveImage;
import com.kniazkov.widgets.view.Button;
import com.kniazkov.widgets.view.ImageWidget;
import com.kniazkov.widgets.view.Markdown;
import com.kniazkov.widgets.view.ModalPopup;
import com.kniazkov.widgets.view.Panel;
import com.kniazkov.widgets.view.ResponsiveGrid;
import com.kniazkov.widgets.view.Section;
import com.kniazkov.widgets.view.TextWidget;
import com.kniazkov.widgets.view.ZoomDecorator;
import java.util.Objects;
import java.util.Optional;
import java.util.List;
import java.util.ResourceBundle;
import java.util.function.Consumer;

/** Page-owned display of one role-filtered message; used in both complete threads and previews. */
final class MessageBlock extends Panel {
    private static final Color SURFACE = new Color(248, 249, 251);
    private final State state;
    private final ResourceBundle texts;
    private final Button quoteNumber;
    private final TextWidget header = new TextWidget("");
    private final Section headerRow = new Section();
    private final Panel content = new Panel();
    private final Panel backlinks = new Panel();
    private List<MessageReferences.Link> shownLinks = List.of();
    private final Panel extras = new Panel();
    private final MessageReferences.ReferenceModel references;
    private final Listener<Visibility.MessageView> onMessage = this::render;
    private final Listener<Optional<MessageReferences.Display>> onMarkup = display -> {
        if (display.isEmpty()) {
            closeImage();
        }
        updateMarkdown();
        updateBacklinks();
    };
    private Markdown markdown;
    private ImageDialog dialog;
    private Visibility.VisibleMessage displayed;

    MessageBlock(State state, ResourceBundle texts, MessageReferences referenceIndex, PageContext context,
                 Consumer<Runnable> schedule) {
        this(state, texts, referenceIndex, context, schedule, null);
    }

    MessageBlock(State state, ResourceBundle texts, MessageReferences referenceIndex, PageContext context,
                 Consumer<Runnable> schedule, TextArea replyEditor) {
        this.state = state;
        this.texts = texts;
        final var style = Panel.getDefaultStyle().derive();
        style.setBgColor(SURFACE);
        style.setWidth("100%");
        style.setBoxSizing(BoxSizing.BORDER_BOX);
        style.setBorderRadius(6);
        style.setMargin(0, 0, 8, 0);
        style.setPadding(10);
        setStyle(style);
        if (replyEditor == null) {
            quoteNumber = null;

        } else {
            final int number = state.getData().number();
            quoteNumber = new Button("№" + number);
            quoteNumber.setAccessibleName(texts.getString("format.reference").formatted(number));
            // Spaces delimit the reference even between '>' and letters or digits in a draft.
            quoteNumber.onClickOnClient(EditSelection.insert(replyEditor, " >>" + number + " ", true));
            headerRow.add(quoteNumber);
        }
        headerRow.add(header);
        add(headerRow);
        add(content);
        add(backlinks);
        add(extras);
        references = referenceIndex.open(context, state.getData().number(), schedule);
        render(state.getData());
        state.addListener(onMessage);
        references.addListener(onMarkup);
        onRetire(() -> {
            state.removeListener(onMessage);
            references.removeListener(onMarkup);
            references.close();
            closeImage();
        });
    }

    void enableAuthorBlock(Moderation policy, PageContext context, Visibility.VisibleMessage message,
                           Consumer<Runnable> schedule) {
        if (message.authorIp().isEmpty() || !policy.isModerator(context)) {
            return;
        }
        final var permission = policy.openAuthor(context, message.id(), schedule);
        final var label = new TextWidget("");
        final var action = new Button(label);
        final var status = new TextWidget("");
        final Listener<Boolean> update = allowed -> label.setText(texts.getString(
                allowed ? "moderation.block" : "moderation.unblock"));
        label.setText(texts.getString(permission.getData() ? "moderation.block" : "moderation.unblock"));
        permission.addListener(update);
        // The UI carries only the persisted message ID back to the server-owned policy.
        action.onClick(event -> {
            try {
                policy.setBlocked(context, message.id(), permission.getData());
                status.setText("");
            } catch (RuntimeException failure) {
                status.setText(texts.getString("moderation.failed"));
            }
        });
        headerRow.add(action);
        headerRow.add(status);
        onRetire(() -> {
            permission.removeListener(update);
            permission.close();
        });
    }

    /** Optional footer for page-supplied links and moderation controls. */
    Panel extras() {
        return extras;
    }

    private void render(Visibility.MessageView view) {
        final String number = "№" + view.number();
        final Visibility.VisibleMessage next = view instanceof Visibility.VisibleMessage message ? message : null;
        final String privacy = next == null ? "" : next.authorIp().map(value -> " · IP: " + value).orElse("");
        if (quoteNumber != null) {
            if (next == null) {
                quoteNumber.hide();
            } else {
                quoteNumber.show();
            }
        }
        if (quoteNumber != null && next == null) {
            header.setText(number);
        } else {
            header.setText((quoteNumber == null ? number : "") + privacy
                    + (next == null || next.hidden() ? " · " + texts.getString("message.hidden") : ""));
        }
        if (displayed != null && next != null && displayed.id().equals(next.id())
                && displayed.image().equals(next.image()) && displayed.thumbnail().equals(next.thumbnail())
                && displayed.body().equals(next.body())) {
            // A moderator's flag update changes the header only; keep the authorized image and focus.
            displayed = next;
            updateBacklinks();
            return;
        }
        displayed = next;
        updateBacklinks();
        closeImage();
        while (content.getChildCount() != 0) {
            content.getChild(0).dispose();
        }
        // Do not keep previously privileged controls or data attached after the projection changes.
        while (extras.getChildCount() != 0) {
            extras.getChild(0).dispose();
        }
        markdown = null;
        if (next == null) {
            return;
        }
        final boolean hasImage = !next.image().isEmpty() && !next.thumbnail().isEmpty();
        final boolean hasBody = !next.body().isBlank();
        if (hasBody) {
            markdown = MessageMarkup.widget("");
            updateMarkdown();
        }
        if (hasImage && hasBody) {
            // Widgets folds the tracks at narrow container widths; the one-column cases need no grid.
            final var layout = new ResponsiveGrid();
            layout.setColumnWidths(250, 0);
            layout.setGap(12);
            layout.add(thumbnail(next));
            layout.add(markdown);
            content.add(layout);
        } else if (hasImage) {
            content.add(thumbnail(next));
        } else if (hasBody) {
            content.add(markdown);
        }
    }

    private void updateMarkdown() {
        if (markdown != null) {
            // The reference index may retract access before the next page-model update.
            markdown.setText(references.getData().map(MessageReferences.Display::markdown).orElse(""));
        }
    }

    private void updateBacklinks() {
        final var links = displayed == null ? List.<MessageReferences.Link>of()
                : references.getData().map(MessageReferences.Display::incoming).orElse(List.of());
        if (shownLinks.equals(links)) {
            return;
        }
        shownLinks = links;
        while (backlinks.getChildCount() != 0) {
            backlinks.getChild(0).dispose();
        }
        if (!links.isEmpty()) {
            final var row = new Section(new TextWidget(texts.getString("message.backlinks") + " "));
            for (var link : links) {
                row.add(new Link(">>" + link.number(), link.address()));
                row.add(new TextWidget(" "));
            }
            backlinks.add(row);
        }
    }

    private Section thumbnail(Visibility.VisibleMessage message) {
        final var image = new ActiveImage(AttachmentDelivery.url(message.id(), AttachmentDelivery.Variant.THUMBNAIL));
        image.setAlternativeText(texts.getString("message.thumbnail"));
        image.setWidth(144);
        image.setHeight(108);
        // A contained box prevents tall or wide attachments from changing the message layout.
        image.setIntrinsicSize(144, 108);
        // The native button gives the ActiveImage keyboard activation and modal focus return.
        final var frame = Button.getDefaultStyle().derive();
        frame.setBgColor(Color.TRANSPARENT);
        frame.setBorderStyle(BorderStyle.NONE);
        frame.setMargin(0);
        frame.setPadding(0);
        final var open = new Button(frame, image);
        open.setAccessibleName(texts.getString("message.openImage"));
        open.onClick(event -> openImage());
        return new Section(open);
    }

    private void openImage() {
        if (dialog != null || !(state.getData() instanceof Visibility.VisibleMessage message)
                || references.getData().isEmpty() || message.image().isEmpty()) {
            return;
        }
        getRootWidget().ifPresent(root -> {
            final var window = new ImageDialog();
            final var style = ModalPopup.getDefaultStyle().derive();
            style.setWidth(() -> "min(90vw, 840px)");
            window.setStyle(style);
            window.setAccessibleName(texts.getString("message.image"));
            window.setCloseOnEscape(true);
            window.setCloseOnOutsideClick(true);
            final var image = new ImageWidget(AttachmentDelivery.url(message.id(), AttachmentDelivery.Variant.MAIN));
            image.setAlternativeText(texts.getString("message.image"));
            final var zoom = new ZoomDecorator(image);
            zoom.setWidth("100%");
            zoom.setHeight(() -> "min(64vh, 500px)");
            zoom.setFitContent(true);
            final var close = new Button(texts.getString("message.closeImage"));
            close.onClick(event -> closeImage());
            window.add(new Section(zoom));
            window.add(new Section(close));
            dialog = window;
            root.add(window);
        });
    }

    private void closeImage() {
        final ImageDialog open = dialog;
        if (open != null) {
            dialog = null;
            open.dispose();
        }
    }

    /** Route Escape, backdrop and the explicit close button through the same cleanup. */
    private final class ImageDialog extends ModalPopup {
        @Override
        public void dismiss() {
            closeImage();
        }
    }

    /** A page may refresh this projection but must not reuse it for another message number. */
    static final class State extends DefaultModel<Visibility.MessageView> {
        State(Visibility.MessageView message) {
            super(Objects.requireNonNull(message));
        }

        @Override
        public boolean setData(Visibility.MessageView message) {
            if (getData().number() != message.number()) {
                throw new IllegalArgumentException("Message block number cannot change");
            }
            return super.setData(message);
        }

        @Override
        public State deriveWithData(Visibility.MessageView message) {
            return new State(message);
        }

        @Override
        protected Visibility.MessageView getDefaultData() {
            return getData();
        }
    }
}
