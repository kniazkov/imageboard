/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.common.Listener;
import com.kniazkov.widgets.view.Button;
import com.kniazkov.widgets.view.HeadingLevel;
import com.kniazkov.widgets.view.Panel;
import com.kniazkov.widgets.view.Section;
import com.kniazkov.widgets.view.TextArea;
import com.kniazkov.widgets.view.TextWidget;
import java.io.IOException;
import java.util.ResourceBundle;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/** One reply draft, owned by the current direct thread page. */
final class ReplyForm extends Panel {
    private static final Logger LOG = Logger.getLogger(ReplyForm.class.getName());
    private final TextArea input = new TextArea("");
    private final TextWidget hint = new TextWidget("");
    private final Button submit;
    private final ResourceBundle texts;
    private final AttachmentField attachment;
    private final Moderation.Publication access;
    private final int maxLength;
    private String body = "";
    private boolean visible;
    private ThreadPublication.ReplyConfirmation confirmation;

    ReplyForm(Configuration config, ResourceBundle texts, ThreadPublication publication, Moderation.Publication access,
              PageContext context, UUID thread, AttachmentField attachment) {
        this.texts = texts;
        this.attachment = attachment;
        this.access = access;
        maxLength = config.text().maxMessageChars();
        final String label = texts.getString("reply.body");
        final var heading = new TextWidget(label);
        heading.setHeadingLevel(HeadingLevel.H2);
        input.setAccessibleName(label);
        submit = new Button(texts.getString("reply.submit"));
        input.onTextInput(value -> {
            body = value;
            refresh();
        });
        submit.onClick(event -> {
            if (!canSubmit()) {
                refresh();
                return;
            }
            try {
                // Keep the same confirmation on retry, including when the first result is uncertain.
                if (confirmation == null) {
                    confirmation = publication.prepareReply(context, thread);
                }
                confirmation.publish(body, attachment.attachments(false));
                confirmation = null;
                body = "";
                input.setText("");
                attachment.reset();
                refresh();
            } catch (SecurityException denied) {
                refresh();
                hint.setText(texts.getString("blocked"));
            } catch (IOException | RuntimeException failure) {
                LOG.log(Level.WARNING, "Could not confirm reply publication", failure);
                hint.setText(texts.getString("reply.failed"));
            }
        });
        final Listener<Boolean> update = ready -> refresh();
        access.addListener(update);
        attachment.readyToSubmit(false).addListener(update);
        attachment.readyToSubmit(true).addListener(update);
        onRetire(() -> {
            access.removeListener(update);
            access.close();
            attachment.readyToSubmit(false).removeListener(update);
            attachment.readyToSubmit(true).removeListener(update);
        });
        add(new Section(heading));
        add(FormatToolbar.create(input, texts));
        add(new Section(input));
        add(attachment);
        add(new Section(hint));
        add(new Section(submit));
        refresh();
    }

    TextArea editor() {
        return input;
    }

    void setThreadVisible(boolean value) {
        visible = value;
        refresh();
    }

    private boolean canSubmit() {
        return visible && access.getData() && !tooLong() && attachment.readyToSubmit(false).getData()
                && (!body.isBlank() || attachment.readyToSubmit(true).getData());
    }

    private boolean tooLong() {
        return body.codePointCount(0, body.length()) > maxLength;
    }

    private void refresh() {
        submit.setDisabledFlag(!canSubmit());
        hint.setText(!access.getData() ? texts.getString("blocked")
                : tooLong() ? texts.getString("reply.limit").formatted(maxLength) : "");
    }
}
