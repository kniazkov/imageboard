/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.Application;
import com.kniazkov.widgets.base.Options;
import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.base.PublicDocument;
import com.kniazkov.widgets.base.PublicPage;
import com.kniazkov.widgets.base.Server;
import com.kniazkov.widgets.view.RootWidget;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;
import java.util.ResourceBundle;

/** Web application with a deliberately empty public file root. */
final class Site implements AutoCloseable {
    private final Application application;
    private final BoardData records;
    private final Path publicRoot;
    private final com.kniazkov.webserver.Server listener;

    private Site(Configuration config) throws IOException {
        final Labels labels = Labels.load(config.language());
        final Application app = new Application(new BoardPage(config, labels, null));
        for (BoardConfiguration board : config.boards()) {
            app.addPage(board.code(), new BoardPage(config, labels, board));
        }
        final Path directory = Files.createTempDirectory("imageboard-public-");
        try {
            records = BoardData.open(config.storage().database());
            // Widgets closes its pages and their subscriptions before application-owned resources.
            app.onClose(records::close);
            listener = Server.start(app, new Options.Builder().setTitle(labels.site())
                    .setLanguage(config.language()).setBindAddress(config.network().bindAddress())
                    .setPort(config.network().port()).setWwwRoot(directory.toString()).build());
        } catch (IOException | RuntimeException | Error failure) {
            app.close();
            try {
                Files.deleteIfExists(directory);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        application = app;
        publicRoot = directory;
    }

    static Site start(Path configuration) throws IOException {
        // Do not open the listener or create any directory until validation succeeds.
        return new Site(Configuration.load(configuration));
    }

    BoardData records() {
        return records;
    }

    int port() {
        return listener.getPort();
    }

    InetAddress address() {
        return listener.getBindAddress();
    }

    @Override
    public void close() throws IOException {
        application.close();
        Files.deleteIfExists(publicRoot);
    }

    private record Labels(String site, String boards, String home) {
        static Labels load(String language) {
            final ResourceBundle texts = ResourceBundle.getBundle("imageboard", Locale.forLanguageTag(language));
            return new Labels(texts.getString("site"), texts.getString("boards"), texts.getString("home"));
        }
    }

    private record BoardPage(Configuration config, Labels labels, BoardConfiguration board) implements PublicPage {
        @Override
        public PublicDocument publicDocument(Map<String, String> parameters) {
            // The same server-rendered, escaped content works even without JavaScript.
            final var blocks = new ArrayList<PublicDocument.Block>();
            if (board == null) {
                blocks.add(PublicDocument.heading(1, labels.boards()));
                for (BoardConfiguration entry : config.boards()) {
                    blocks.add(PublicDocument.link(entry.route() + " · " + entry.title(), entry.route()));
                    blocks.add(PublicDocument.paragraph(entry.description()));
                }
                return new PublicDocument(labels.boards() + " · " + labels.site(), labels.site(), "", "", blocks);
            }
            blocks.add(PublicDocument.link(labels.home(), "/"));
            blocks.add(PublicDocument.heading(1, board.title()));
            blocks.add(PublicDocument.paragraph(board.description()));
            return new PublicDocument(board.title() + " · " + labels.site(), board.description(), "", "", blocks);
        }

        @Override
        public void create(RootWidget root, PageContext context) {
            // Pages are read-only for now: there are no live controls to mount.
        }
    }
}
