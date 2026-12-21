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
import com.kniazkov.widgets.common.Listener;
import com.kniazkov.widgets.view.Button;
import com.kniazkov.widgets.view.Panel;
import com.kniazkov.widgets.view.RootWidget;
import com.kniazkov.widgets.view.Section;
import com.kniazkov.widgets.view.TextWidget;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.function.Consumer;

/** Web application with a deliberately empty public file root. */
final class Site implements AutoCloseable {
    private final Application application;
    private final BoardData records;
    private final ThreadPublication threads;
    private final Visibility visibility;
    private final MessageReferences references;
    private final ResourceBundle presentation;
    private final Path publicRoot;
    private final Path privateUploads;
    private final Configuration configuration;
    private final Moderation moderation;
    private final ScheduledThreadPoolExecutor uploadTasks;
    private final com.kniazkov.webserver.Server listener;

    private Site(Configuration config) throws IOException {
        configuration = config;
        final Labels labels = Labels.load(config.language());
        presentation = ResourceBundle.getBundle("imageboard", Locale.forLanguageTag(config.language()));
        final Path directory = Files.createTempDirectory("imageboard-public-");
        final Path uploadDirectory;
        try {
            uploadDirectory = Files.createTempDirectory("imageboard-upload-");
        } catch (IOException | RuntimeException | Error failure) {
            deleteAfterFailure(directory, failure);
            throw failure;
        }
        try {
            records = BoardData.open(config.storage().database());
        } catch (IOException | RuntimeException | Error failure) {
            deleteAfterFailure(uploadDirectory, failure);
            deleteAfterFailure(directory, failure);
            throw failure;
        }
        privateUploads = uploadDirectory;
        moderation = new Moderation(records, config.moderatorIp());
        threads = new ThreadPublication(config, records, moderation);
        visibility = new Visibility(records, moderation);
        final ExecutorService updates = Executors.newSingleThreadExecutor(
                Thread.ofVirtual().name("imageboard-policy-", 0).factory());
        uploadTasks = new ScheduledThreadPoolExecutor(1, Thread.ofVirtual().name("imageboard-uploads-", 0).factory());
        uploadTasks.setRemoveOnCancelPolicy(true);
        uploadTasks.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        final Application app = new Application(new BoardPage(config, labels, null, moderation, updates));
        try {
            // Widgets retires pages before application cleanup. Reverse order stops the updater first.
            app.onClose(records::close);
            // Field retirement cancels deadlines and queues final cleanup before executor shutdown.
            app.onClose(uploadTasks::close);
            references = new MessageReferences(records, moderation);
            app.onClose(references::close);
            app.onClose(updates::shutdownNow);
            app.addPage(ThreadPage.ROUTE, new ThreadPage(config, presentation, visibility, references, updates, threads, moderation,
                    this::attachmentField));
            for (BoardConfiguration board : config.boards()) {
                app.addPage(board.code(), new BoardPage(config, labels, board, moderation, updates));
            }
            final var options = new Options.Builder().setTitle(labels.site())
                    .setLanguage(config.language()).setBindAddress(config.network().bindAddress())
                    .setPort(config.network().port()).setBindPageToRemoteAddress(true)
                    .setWwwRoot(directory.toString())
                    .addProtectedResourceSource(new AttachmentDelivery(config, visibility).source());
            listener = Server.start(app, AttachmentField.configureUploads(options, config.images().maxUploadBytes(),
                    privateUploads).build());
        } catch (RuntimeException | Error failure) {
            app.close();
            deleteAfterFailure(uploadDirectory, failure);
            deleteAfterFailure(directory, failure);
            throw failure;
        }
        application = app;
        publicRoot = directory;
    }

    private static void deleteAfterFailure(Path directory, Throwable failure) {
        try {
            Files.deleteIfExists(directory);
        } catch (IOException cleanup) {
            failure.addSuppressed(cleanup);
        }
    }

    static Site start(Path configuration) throws IOException {
        // Do not open the listener or create any directory until validation succeeds.
        return new Site(Configuration.load(configuration));
    }

    BoardData records() {
        return records;
    }

    ThreadPublication threads() {
        return threads;
    }

    Visibility visibility() {
        return visibility;
    }

    MessageReferences references() {
        return references;
    }

    AttachmentField attachmentField(PageContext context, Consumer<Runnable> schedule) {
        return new AttachmentField(threads.images(), moderation, context, presentation,
                configuration.images().maxUploadBytes(), uploadTasks, schedule);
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
        Files.deleteIfExists(privateUploads);
        Files.deleteIfExists(publicRoot);
    }

    private record Labels(String site, String boards, String home, String blocked) {
        static Labels load(String language) {
            final ResourceBundle texts = ResourceBundle.getBundle("imageboard", Locale.forLanguageTag(language));
            return new Labels(texts.getString("site"), texts.getString("boards"), texts.getString("home"), texts.getString("blocked"));
        }
    }

    private final class BoardPage implements PublicPage {
        private final Configuration config;
        private final Labels labels;
        private final BoardConfiguration board;
        private final Moderation moderation;
        private final ExecutorService updates;

        BoardPage(Configuration config, Labels labels, BoardConfiguration board,
                  Moderation moderation, ExecutorService updates) {
            this.config = config;
            this.labels = labels;
            this.board = board;
            this.moderation = moderation;
            this.updates = updates;
        }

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
            if (board == null) {
                return;
            }
            final Consumer<Runnable> schedule = action -> {
                // A database callback must never wait for a page lock.
                try {
                    updates.execute(() -> root.execute(action));
                } catch (RejectedExecutionException ignored) {
                    // The application is shutting down; the page is already being retired.
                }
            };
            final var access = moderation.open(context, schedule);
            final TextWidget hint = new TextWidget(access.getData() ? "" : labels.blocked());
            final Listener<Boolean> updateHint = allowed -> hint.setText(allowed ? "" : labels.blocked());
            access.addListener(updateHint);
            root.onClose(() -> {
                access.removeListener(updateHint);
                access.close();
            });
            final Panel column = PageSpacing.readingColumn(root);
            column.add(new Section(hint));
            final var create = new Button(presentation.getString("thread.create"));
            final var trigger = PageSpacing.row(0, 12, create);
            final var controls = new Panel(trigger);
            create.setDisabledFlag(!access.getData());
            final Listener<Boolean> enableCreate = allowed -> create.setDisabledFlag(!allowed);
            access.addListener(enableCreate);
            root.onClose(() -> access.removeListener(enableCreate));
            create.onClick(event -> {
                if (access.getData() && controls.getChild(0) == trigger) {
                    controls.add(new NewThreadForm(root, config, presentation, board.code(),
                            threads.prepare(context, board.code()), access, attachmentField(context, schedule)));
                    trigger.remove();
                    // Keep the form outside BoardOverview so reordering never retires this draft.
                }
            });
            column.add(controls);
            column.add(new BoardOverview(visibility, references, board, context, presentation,
                    config.threadsPerPage(), schedule, moderation));
        }
    }
}
