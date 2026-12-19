/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.common.Listener;
import com.kniazkov.widgets.view.Button;
import com.kniazkov.widgets.view.InputField;
import com.kniazkov.widgets.view.Panel;
import com.kniazkov.widgets.view.RootWidget;
import com.kniazkov.widgets.view.Section;
import com.kniazkov.widgets.view.TextArea;
import com.kniazkov.widgets.view.TextWidget;
import java.io.IOException;
import java.util.ResourceBundle;
import java.util.logging.Level;
import java.util.logging.Logger;

/** A per-page first-post draft, separate from the reactive board listing. */
final class NewThreadForm extends Panel {
    private static final Logger LOG = Logger.getLogger(NewThreadForm.class.getName());
    private final Button submit;
    private final TextWidget hint = new TextWidget("");
    private final Moderation.Publication access;
    private final AttachmentField attachment;
    private final ResourceBundle texts;
    private final Configuration config;
    private String title = "";
    private String body = "";
    private boolean published;

    NewThreadForm(RootWidget root, Configuration config, ResourceBundle texts, String board,
                  ThreadPublication.Confirmation publication, Moderation.Publication access,
                  AttachmentField attachment) {
        this.config = config;
        this.texts = texts;
        this.access = access;
        this.attachment = attachment;
        final String titleLabel = texts.getString("thread.create.title");
        final String bodyLabel = texts.getString("thread.create.body");
        final InputField titleField = new InputField();
        titleField.setAccessibleName(titleLabel);
        final TextArea bodyField = new TextArea("");
        bodyField.setAccessibleName(bodyLabel);
        titleField.onTextInput(value -> {
            title = value;
            refresh();
        });
        bodyField.onTextInput(value -> {
            body = value;
            refresh();
        });
        submit = new Button(texts.getString("thread.create.submit"));
        submit.onClick(event -> {
            if (!canSubmit()) {
                refresh();
                return;
            }
            try {
                // Keep this confirmation across retries so duplicate clicks cannot write another thread.
                final var result = publication.publish(title, body, attachment.attachments(true));
                published = true;
                refresh();
                root.goToPage(MessageReferences.threadAddress(board, result.threadId(), result.number()));
            } catch (SecurityException denied) {
                refresh();
                hint.setText(texts.getString("blocked"));
            } catch (IOException | RuntimeException failure) {
                LOG.log(Level.WARNING, "Could not confirm thread publication", failure);
                hint.setText(texts.getString("thread.create.failed"));
            }
        });
        final Listener<Boolean> refresh = allowed -> refresh();
        access.addListener(refresh);
        attachment.readyToSubmit(true).addListener(refresh);
        onRetire(() -> {
            access.removeListener(refresh);
            attachment.readyToSubmit(true).removeListener(refresh);
        });
        add(new Section(new TextWidget(titleLabel)));
        add(new Section(titleField));
        add(new Section(new TextWidget(bodyLabel)));
        add(FormatToolbar.create(bodyField, texts));
        add(new Section(bodyField));
        add(attachment);
        add(new Section(hint));
        add(new Section(submit));
        refresh();
    }

    private boolean canSubmit() {
        return !published && access.getData() && attachment.readyToSubmit(true).getData()
                && !title.isBlank() && !body.isBlank() && !tooLong();
    }

    private boolean tooLong() {
        return title.codePointCount(0, title.length()) > config.text().maxTitleChars()
                || body.codePointCount(0, body.length()) > config.text().maxMessageChars();
    }

    private void refresh() {
        submit.setDisabledFlag(!canSubmit());
        hint.setText(tooLong() ? texts.getString("thread.create.limits")
                .formatted(config.text().maxTitleChars(), config.text().maxMessageChars()) : "");
    }
}
