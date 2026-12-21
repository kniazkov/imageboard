/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.view.Button;
import com.kniazkov.widgets.view.Section;
import com.kniazkov.widgets.view.TextWidget;
import java.util.ResourceBundle;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/** A moderator-only control whose label follows the persisted visibility projection. */
final class VisibilityControl extends Section {
    private static final Logger LOG = Logger.getLogger(VisibilityControl.class.getName());
    private final TextWidget label = new TextWidget("");
    private final Button button = new Button(label);
    private final TextWidget status = new TextWidget("");
    private final String hide;
    private final String restore;
    private boolean hidden;

    VisibilityControl(ResourceBundle texts, String kind, Consumer<Boolean> change) {
        hide = texts.getString("moderation.hide." + kind);
        restore = texts.getString("moderation.restore." + kind);
        button.onClick(event -> {
            try {
                // Commit an explicit state; repeated clicks before the projection arrives are idempotent.
                change.accept(!hidden);
                status.setText("");
            } catch (RuntimeException failure) {
                LOG.log(Level.WARNING, "Could not update moderation state", failure);
                status.setText(texts.getString("moderation.failed"));
            }
        });
        add(button);
        add(status);
        setHiddenState(false);
    }

    void setHiddenState(boolean value) {
        hidden = value;
        label.setText(hidden ? restore : hide);
    }
}
