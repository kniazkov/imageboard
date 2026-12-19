/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.base.Options;
import com.kniazkov.widgets.base.PageContext;
import com.kniazkov.widgets.common.Listener;
import com.kniazkov.widgets.common.UploadLimits;
import com.kniazkov.widgets.common.UploadedFile;
import com.kniazkov.widgets.model.BooleanModel;
import com.kniazkov.widgets.model.Model;
import com.kniazkov.widgets.view.Button;
import com.kniazkov.widgets.view.FileLoader;
import com.kniazkov.widgets.view.Panel;
import com.kniazkov.widgets.view.Section;
import com.kniazkov.widgets.view.TextWidget;
import com.kniazkov.widgets.view.UploadingFile;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.ResourceBundle;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Logger;

/** One unpublished attachment draft, owned by one open form. */
final class AttachmentField extends Panel {
    static final long TIMEOUT_MS = 300_000;
    private static final Logger LOG = Logger.getLogger(AttachmentField.class.getName());
    private final AttachmentImages images;
    private final Moderation moderation;
    private final PageContext context;
    private final ResourceBundle texts;
    private final Consumer<Runnable> schedule;
    private final ScheduledExecutorService background;
    private final FileLoader loader;
    private final Button clear;
    private final TextWidget status = new TextWidget("");
    private final BooleanModel requiredReady = new BooleanModel(false);
    private final BooleanModel optionalReady = new BooleanModel(false);
    private final Moderation.Publication access;
    private final Listener<Boolean> accessListener = allowed -> {
        if (!allowed) {
            discardSelection();
        }
        show(allowed ? (this.stage == Stage.BLOCKED ? Stage.EMPTY : this.stage) : Stage.BLOCKED, 0);
    };
    private Stage stage = Stage.EMPTY;
    private Selection current;
    private AttachmentImages.Copies ready;

    AttachmentField(AttachmentImages images, Moderation moderation, PageContext context, ResourceBundle texts,
                    int maxBytes, ScheduledExecutorService background, Consumer<Runnable> schedule) {
        this.images = images;
        this.moderation = moderation;
        this.context = context;
        this.texts = texts;
        this.schedule = schedule;
        this.background = background;
        loader = new FileLoader(texts.getString("upload.choose"));
        loader.setMultipleInputFlag(false);
        loader.setAcceptedFiles(".jpg,.jpeg,.png,.gif,.heic,.heif,image/jpeg,image/png,image/gif,image/heic,image/heif");
        loader.onSelect(this::select);
        loader.onRejected(rejection -> {
            // An oversized replacement never reaches onSelect, but still supersedes the old draft.
            discardSelection();
            show(moderation.canPublish(context) ? Stage.FAILED : Stage.BLOCKED, 0);
        });
        clear = new Button(texts.getString("upload.clear"));
        clear.onClick(event -> reset());
        add(new Section(loader, clear));
        add(new Section(status));
        add(new Section(new TextWidget(texts.getString("upload.limit").formatted(maxBytes))));
        access = moderation.open(context, schedule);
        access.addListener(accessListener);
        show(access.getData() ? Stage.EMPTY : Stage.BLOCKED, 0);
        onRetire(() -> {
            access.removeListener(accessListener);
            access.close();
            discardSelection();
        });
    }

    static Options.Builder configureUploads(Options.Builder options, int maximum, Path directory) {
        // Allow a replacement descriptor to be registered before its predecessor is cancelled.
        return options.setMaxFileSize(maximum).setUploadProcessing(2, 6)
                .setUploadLimits(new UploadLimits(2, 16, 8L * maximum, TIMEOUT_MS, 128, 60_000, directory));
    }

    Model<Boolean> readyToSubmit(boolean required) {
        return required ? requiredReady : optionalReady;
    }

    List<AttachmentImages.Copies> attachments(boolean required) {
        if (!readyToSubmit(required).getData() || !moderation.canPublish(context)) {
            throw new IllegalStateException("Attachment draft is not ready");
        }
        return ready == null ? List.of() : List.of(ready);
    }

    void reset() {
        discardSelection();
        show(moderation.canPublish(context) ? Stage.EMPTY : Stage.BLOCKED, 0);
    }

    private void select(UploadingFile descriptor) {
        discardSelection();
        if (!moderation.canPublish(context)) {
            descriptor.cancel();
            show(Stage.BLOCKED, 0);
            return;
        }
        final Selection selection = new Selection(descriptor);
        current = selection;
        show(Stage.UPLOADING, 0);
        descriptor.getLoadingPercentageModel().addListener(selection.progress);
        descriptor.onLoad(file -> prepare(selection, file));
        selection.timeout = background.schedule(() -> schedule.accept(() -> {
            if (current == selection) {
                discardSelection();
                show(Stage.FAILED, 0);
            }
        }), TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    private void prepare(Selection selection, UploadedFile upload) {
        final var descriptor = selection.descriptor;
        if (!descriptor.executeOnRoot(() -> {
            if (current == selection) {
                show(Stage.PROCESSING, 0);
            }
        })) {
            return;
        }
        AttachmentImages.Copies pair = null;
        final boolean[] adopted = {false};
        try {
            // FileLoader already runs on a bounded worker. Use UploadedFile only during this callback.
            pair = images.store(upload);
            final var prepared = pair;
            descriptor.executeOnRoot(() -> {
                if (current == selection) {
                    finish(selection);
                    if (moderation.canPublish(context)) {
                        ready = prepared;
                        adopted[0] = true;
                        show(Stage.READY, 0);
                    } else {
                        show(Stage.BLOCKED, 0);
                    }
                }
            });
        } catch (IOException | RuntimeException failure) {
            descriptor.executeOnRoot(() -> {
                if (current == selection) {
                    finish(selection);
                    show(moderation.canPublish(context) ? Stage.FAILED : Stage.BLOCKED, 0);
                }
            });
        } finally {
            if (pair != null && !adopted[0]) {
                // A late worker never overwrites the newest selection or leaks its unused files.
                cleanup(pair);
            }
        }
    }

    private void finish(Selection selection) {
        current = null;
        selection.descriptor.getLoadingPercentageModel().removeListener(selection.progress);
        if (selection.timeout != null) {
            selection.timeout.cancel(false);
        }
    }

    private void discardSelection() {
        final var selecting = current;
        if (selecting != null) {
            finish(selecting);
            selecting.descriptor.cancel();
        }
        final var previous = ready;
        ready = null;
        if (previous != null) {
            try {
                background.execute(() -> cleanup(previous));
            } catch (RejectedExecutionException closed) {
                // App shutdown normally drains this executor after page retirement.
                cleanup(previous);
            }
        }
    }

    private void cleanup(AttachmentImages.Copies copies) {
        try {
            images.discard(copies);
        } catch (IOException failure) {
            LOG.warning("Could not remove unpublished attachment");
        }
    }

    private void show(Stage next, int percentage) {
        stage = next;
        final String text = texts.getString("upload." + next.label);
        status.setText(next == Stage.UPLOADING ? text.formatted(percentage) : text);
        loader.setDisabledFlag(next == Stage.BLOCKED);
        clear.setDisabledFlag(next == Stage.EMPTY || next == Stage.BLOCKED);
        requiredReady.setData(next == Stage.READY);
        optionalReady.setData(next == Stage.EMPTY || next == Stage.READY);
    }

    private enum Stage {
        EMPTY("empty"), UPLOADING("uploading"), PROCESSING("processing"), READY("ready"), FAILED("failed"), BLOCKED("blocked");
        private final String label;
        Stage(String label) {
            this.label = label;
        }
    }

    private final class Selection {
        private final UploadingFile descriptor;
        private final Listener<Integer> progress = value -> schedule.accept(() -> {
            if (current == this && stage == Stage.UPLOADING) {
                show(Stage.UPLOADING, value);
            }
        });
        private ScheduledFuture<?> timeout;

        Selection(UploadingFile descriptor) {
            this.descriptor = descriptor;
        }
    }
}
