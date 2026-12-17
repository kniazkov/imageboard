/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.common.Color;
import com.kniazkov.widgets.view.Markdown;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.regex.Pattern;

/** Finds imageboard references once; Widgets still performs all HTML rendering and escaping. */
final class MessageMarkup {
    private static final Pattern EXISTING_LINK = Pattern.compile("!?\\[[^\\]\\n]+\\]\\([^\\s()]*\\)");
    private static final Pattern QUOTE = Pattern.compile("^ {0,3}>(?!>) ?");
    private static final Pattern BULLET = Pattern.compile("^ *(?:[-+*]|[0-9]{1,9}[.)]) +");
    private static final Pattern FENCE = Pattern.compile("^ *(`{3,}|~{3,}).*$");
    private static final String PUNCTUATION = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~";
    private static final Color GREEN = new Color(46, 112, 47);

    private MessageMarkup() {
    }

    static Markdown widget(String markdown) {
        final Markdown widget = new Markdown(markdown);
        widget.setMode(Markdown.Mode.SHORT_MESSAGE);
        widget.setQuoteColor(GREEN);
        return widget;
    }

    static Parsed parse(String body) {
        final String text = body.replace("\r\n", "\n").replace('\r', '\n');
        final List<Edit> edits = new ArrayList<>();
        final Set<Integer> targets = new HashSet<>();
        final int[] paragraphEnds = paragraphEnds(text);
        int i = 0;
        while (i < text.length()) {
            final int end = paragraphEnds[i];
            if (end < 0) {
                i++;
                continue;
            }
            final char c = text.charAt(i);
            if (c == '\\' && i + 1 < end && PUNCTUATION.indexOf(text.charAt(i + 1)) >= 0) {
                i += 2;
                continue;
            }
            if (c == '`') {
                final int next = run(text, i, end, c);
                i = afterCode(text, next, end, next - i);
                continue;
            }
            if (c == '[' || c == '!') {
                final var link = EXISTING_LINK.matcher(text).region(i, end);
                if (link.lookingAt()) {
                    i = link.end();
                    continue;
                }
            }
            if (text.startsWith(">>", i) && (i == 0 || text.charAt(i - 1) != '>')) {
                int stop = i + 2;
                while (stop < end && text.charAt(stop) >= '0' && text.charAt(stop) <= '9') {
                    stop++;
                }
                if (stop > i + 2) {
                    if (stop == end || !Character.isLetterOrDigit(text.codePointAt(stop))) {
                        try {
                            final int number = Integer.parseInt(text, i + 2, stop, 10);
                            if (number > 0) {
                                targets.add(number);
                                edits.add(new Edit(i, stop, number, null));
                            }
                        } catch (NumberFormatException ignored) {
                            // A value outside site numbering is ordinary text.
                        }
                    }
                    i = stop;
                    continue;
                }
            }
            final int urlEnd = webEnd(text, i, end);
            if (urlEnd > i) {
                edits.add(new Edit(i, urlEnd, 0, text.substring(i, urlEnd)));
                i = urlEnd;
                continue;
            }
            i++;
        }
        return new Parsed(text, List.copyOf(edits), Set.copyOf(targets));
    }

    /**
     * Mark fenced regions and bound inline code to its surrounding text. The quote/list prefixes
     * are stripped only for block classification; the underlying Widgets Markdown input stays intact.
     */
    private static int[] paragraphEnds(String text) {
        final int[] result = new int[text.length()];
        final String[] lines = text.split("\n", -1);
        final var pending = new ArrayList<Line>();
        int offset = 0;
        String fence = null;
        int previousQuoteDepth = 0;
        int fenceDepth = 0;
        for (String line : lines) {
            String content = line;
            int depth = 0;
            var quote = QUOTE.matcher(content);
            while (quote.find()) {
                depth++;
                content = content.substring(quote.end());
                quote = QUOTE.matcher(content);
            }
            final var bullet = BULLET.matcher(content);
            final boolean list = bullet.find();
            if (list) {
                content = content.substring(bullet.end());
            }
            if (fence != null && depth != fenceDepth) {
                fence = null;
            }
            final var marker = FENCE.matcher(content);
            final int next = Math.min(text.length(), offset + line.length() + 1);
            if (fence != null) {
                if (marker.matches() && marker.group(1).startsWith(fence)
                        && content.strip().equals(marker.group(1))) {
                    fence = null;
                }
                java.util.Arrays.fill(result, offset, next, -1);
            } else if (marker.matches()) {
                finish(result, pending, offset);
                fence = marker.group(1);
                fenceDepth = depth;
                java.util.Arrays.fill(result, offset, next, -1);
            } else {
                if (content.isBlank() || list || depth != previousQuoteDepth || content.matches("^ {0,3}#{1,6}(?:\\s.*)?$")) {
                    finish(result, pending, offset);
                }
                if (content.isBlank()) {
                    java.util.Arrays.fill(result, offset, next, -1);
                } else {
                    pending.add(new Line(offset, next));
                }
            }
            previousQuoteDepth = depth;
            offset = next;
        }
        finish(result, pending, text.length());
        return result;
    }

    private static void finish(int[] result, List<Line> pending, int end) {
        for (Line span : pending) {
            java.util.Arrays.fill(result, span.start(), span.end(), end);
        }
        pending.clear();
    }

    private static int run(String text, int start, int end, char value) {
        int i = start;
        while (i < end && text.charAt(i) == value) {
            i++;
        }
        return i;
    }

    private static int afterCode(String text, int start, int end, int length) {
        for (int i = start; i < end; i++) {
            if (text.charAt(i) == '`') {
                final int closing = run(text, i, end, '`');
                if (closing - i == length) {
                    return closing;
                }
                i = closing - 1;
            }
        }
        return start;
    }

    private static int webEnd(String text, int start, int end) {
        if (start > 0 && (Character.isLetterOrDigit(text.charAt(start - 1)) || text.charAt(start - 1) == '_')) {
            return start;
        }
        if (!text.regionMatches(true, start, "https://", 0, 8) && !text.regionMatches(true, start, "http://", 0, 7)) {
            return start;
        }
        int stop = start;
        int parentheses = 0;
        while (stop < end && !Character.isWhitespace(text.charAt(stop)) && "<>[]\\\"'`".indexOf(text.charAt(stop)) < 0) {
            if (text.charAt(stop) == '(') {
                parentheses++;
            } else if (text.charAt(stop) == ')' && --parentheses < 0) {
                break;
            }
            stop++;
        }
        while (stop > start && ".,;:!?".indexOf(text.charAt(stop - 1)) >= 0) {
            stop--;
        }
        try {
            return URI.create(text.substring(start, stop)).getHost() == null ? start : stop;
        } catch (IllegalArgumentException invalid) {
            return start;
        }
    }

    record Parsed(String text, List<Edit> edits, Set<Integer> targets) {
        String render(IntFunction<String> address) {
            final var prepared = new StringBuilder(text.length());
            int offset = 0;
            for (Edit edit : edits) {
                prepared.append(text, offset, edit.start());
                final String link = edit.number() == 0 ? edit.web() : address.apply(edit.number());
                if (link == null) {
                    prepared.append(text, edit.start(), edit.end());
                } else {
                    // Widgets requires a parenthesis-free destination. The on-screen URL stays unchanged.
                    prepared.append('[').append(text, edit.start(), edit.end()).append("](")
                            .append(link.replace("(", "%28").replace(")", "%29")).append(')');
                }
                offset = edit.end();
            }
            return prepared.append(text, offset, text.length()).toString();
        }
    }

    private record Edit(int start, int end, int number, String web) { }

    private record Line(int start, int end) { }
}
