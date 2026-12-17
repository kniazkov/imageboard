/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

/** Settings for one board; the route is derived from the validated code. */
public record BoardConfiguration(String code, String title, String description, int capacity, int bumpLimit) {
    public String route() {
        return "/" + code;
    }
}
