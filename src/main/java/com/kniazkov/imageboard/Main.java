/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.widgets.db.persistence.PersistenceException;
import java.io.PrintStream;
import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/** Startup command; configuration validation precedes opening application resources. */
public final class Main {
    private Main() { }

    public static void main(String[] args) {
        final int result = run(args, System.out, System.err);
        if (result != 0) {
            System.exit(result);
        }
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length > 1) {
            err.println("Использование: Main [путь к JSON]");
            return 2;
        }
        try {
            try (Site site = Site.start(Path.of(args.length == 0 ? "imageboard.json" : args[0]))) {
                final CountDownLatch shutdown = new CountDownLatch(1);
                final Thread hook = new Thread(() -> {
                    try {
                        site.close();
                    } catch (IOException exception) {
                        err.println(exception.getMessage());
                    } finally {
                        shutdown.countDown();
                    }
                }, "imageboard-shutdown");
                Runtime.getRuntime().addShutdownHook(hook);
                try {
                    final String ip = site.address().getHostAddress();
                    final String host = ip.indexOf(':') >= 0 ? "[" + ip + "]" : ip;
                    out.println("http://" + host + ":" + site.port() + "/");
                    shutdown.await();
                } finally {
                    if (shutdown.getCount() != 0) {
                        Runtime.getRuntime().removeShutdownHook(hook);
                    }
                }
            }
            return 0;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return 0;
        } catch (PersistenceException exception) {
            err.println("Ошибка базы данных: " + exception.getMessage());
            return 1;
        } catch (IOException | InvalidPathException | IllegalStateException exception) {
            err.println("Ошибка конфигурации: " + exception.getMessage());
            return 1;
        }
    }
}
