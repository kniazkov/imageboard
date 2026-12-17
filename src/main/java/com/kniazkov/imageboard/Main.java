/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import java.io.PrintStream;
import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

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
            final Configuration settings = Configuration.load(Path.of(args.length == 0 ? "imageboard.json" : args[0]));
            out.println("Конфигурация проверена: " + settings.language() + ", досок: " + settings.boards().size());
            return 0;
        } catch (IOException | InvalidPathException exception) {
            err.println("Ошибка конфигурации: " + exception.getMessage());
            return 1;
        }
    }
}
