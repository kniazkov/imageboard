/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.client.EditSelection;
import com.kniazkov.widgets.view.Button;
import com.kniazkov.widgets.view.Section;
import com.kniazkov.widgets.view.Stack;
import com.kniazkov.widgets.view.TextArea;
import java.util.List;
import java.util.ResourceBundle;

/** Markers supported by Widgets SHORT_MESSAGE, shared by both editors. */
final class FormatToolbar {
    private static final List<Format> FORMATS = List.of(
            new Format("link", "[", "](https://example.com)"),
            new Format("bold", "**", "**"),
            new Format("italic", "*", "*"),
            new Format("underline", "__", "__"),
            new Format("strike", "~~", "~~"),
            new Format("spoiler", "||", "||"),
            new Format("quote", "> ", null),
            new Format("code", "\n```\n", "\n```\n")
    );

    private FormatToolbar() { }

    static Stack create(TextArea editor, ResourceBundle texts) {
        final var toolbar = new Stack(Stack.Direction.HORIZONTAL);
        toolbar.setGap(6);
        toolbar.setWrap(true);
        toolbar.setAlignment(Stack.Alignment.START);
        for (Format format : FORMATS) {
            final var button = new Button(texts.getString("format." + format.name()));
            // Edit and flush on the local client before any subsequent Publish event.
            button.onClickOnClient(format.after() == null
                    ? EditSelection.prefixLines(editor, format.before(), true)
                    : EditSelection.wrap(editor, format.before(), format.after(), true));
            toolbar.add(new Section(button));
        }
        return toolbar;
    }

    private record Format(String name, String before, String after) { }
}
