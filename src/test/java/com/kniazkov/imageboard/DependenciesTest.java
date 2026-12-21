/*
 * Copyright (c) 2026 Ivan Kniazkov
 */
package com.kniazkov.imageboard;

import com.kniazkov.json.JsonObject;
import com.kniazkov.widgets.base.ReleaseInfo;
import com.kniazkov.widgets.images.ImageDecodeLimits;
import com.kniazkov.widgets.images.ImageOutputLimits;
import com.kniazkov.widgets.images.ImageProcessor;
import com.kniazkov.widgets.images.ProcessedImage;
import com.kniazkov.widgets.view.RootWidget;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Collections;
import javax.imageio.ImageIO;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public final class DependenciesTest {
    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void loadsExactlyOneWidgetsRuntime() throws Exception {
        assertEquals("0.2.6", ReleaseInfo.version());
        final String resource = RootWidget.class.getName().replace('.', '/') + ".class";
        // The full Widgets JAR already includes these classes; split modules would duplicate them.
        assertEquals(1, Collections.list(RootWidget.class.getClassLoader().getResources(resource)).size());
    }

    @Test
    public void processesAnImageWithWidgets() throws Exception {
        final BufferedImage image = new BufferedImage(8, 4, BufferedImage.TYPE_INT_ARGB);
        final ByteArrayOutputStream input = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, "png", input));
        final ProcessedImage output = ImageProcessor.processStatic(
                input.toByteArray(), ImageDecodeLimits.defaults(), new ImageOutputLimits(4, 4, 4096));
        assertEquals(4, output.width());
        assertEquals(2, output.height());
        assertEquals("image/png", output.contentType());
    }

    @Test
    public void storesDataInTemporarySqliteDatabase() throws Exception {
        final Path database = temporaryFolder.getRoot().toPath().resolve("smoke.sqlite");
        final String url = "jdbc:sqlite:" + database;
        final JsonObject config = new JsonObject();
        config.addString("board", "b");
        try (Connection connection = DriverManager.getConnection(url);
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE config (document TEXT NOT NULL)");
            try (var insert = connection.prepareStatement("INSERT INTO config VALUES (?)")) {
                insert.setString(1, config.toString());
                assertEquals(1, insert.executeUpdate());
            }
        }
        // Reopen the file rather than reading from the original JDBC connection.
        try (Connection connection = DriverManager.getConnection(url);
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT document FROM config")) {
            assertTrue(rows.next());
            assertEquals(config.toString(), rows.getString(1));
        }
    }
}
