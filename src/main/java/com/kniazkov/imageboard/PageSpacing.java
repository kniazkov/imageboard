/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.common.BoxSizing;
import com.kniazkov.widgets.view.FormField;
import com.kniazkov.widgets.view.InlineWidget;
import com.kniazkov.widgets.view.InputField;
import com.kniazkov.widgets.view.Panel;
import com.kniazkov.widgets.view.PanelStyle;
import com.kniazkov.widgets.view.Section;
import com.kniazkov.widgets.view.RootWidget;
import com.kniazkov.widgets.view.Stack;

/** Layout shared by the board, thread, and both composers. */
final class PageSpacing {
    private PageSpacing() { }

    static Panel readingColumn(RootWidget root) {
        final var style = Panel.getDefaultStyle().derive();
        style.setBoxSizing(BoxSizing.BORDER_BOX);
        style.setWidth(() -> "min(100%, 960px)");
        style.setPadding(8, 8, 8, 20);
        // Center a bounded reading column using the layout widget, not an unsupported absolute margin.
        final Panel column = new Panel(style);
        final Stack frame = new Stack();
        frame.setAlignment(Stack.Alignment.CENTER);
        frame.add(column);
        root.add(frame);
        return column;
    }

    static PanelStyle composer() {
        final var style = Panel.getDefaultStyle().derive();
        style.setBoxSizing(BoxSizing.BORDER_BOX);
        style.setWidth("100%");
        style.setMargin(0, 0, 12, 16);
        style.setPadding(0, 0, 8, 0);
        return style;
    }

    static Section row(int top, int bottom, InlineWidget<?>... items) {
        final var style = Section.getDefaultStyle().derive();
        style.setMargin(0, 0, top, bottom);
        return new Section(style, items);
    }

    static Stack actions(int gap, InlineWidget<?>... items) {
        final var group = new Stack(Stack.Direction.HORIZONTAL);
        group.setAlignment(Stack.Alignment.START);
        group.setWrap(true);
        group.setGap(gap);
        for (InlineWidget<?> item : items) {
            group.add(new Section(item));
        }
        return group;
    }

    static FormField field(String name, String caption, InputField editor) {
        // FormField caps the editor to its own available width on narrow screens.
        editor.setWidth(640);
        return new FormField(name, caption, editor);
    }
}
