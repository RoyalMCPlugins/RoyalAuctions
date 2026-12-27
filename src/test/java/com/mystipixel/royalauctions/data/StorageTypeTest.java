package com.mystipixel.royalauctions.data;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class StorageTypeTest {

    @TempDir
    Path dir;

    private final Logger logger = mock(Logger.class);

    @Test
    void mariadbIsMysql() {
        File file = dir.resolve("auctions.db").toFile();
        assertEquals(AuctionDatabase.Type.MYSQL, AuctionDatabase.typeOf("mysql", file, logger));
        assertEquals(AuctionDatabase.Type.MYSQL, AuctionDatabase.typeOf(" MariaDB ", file, logger));
        assertEquals(AuctionDatabase.Type.SQLITE, AuctionDatabase.typeOf("sqlite", file, logger));
        verifyNoInteractions(logger);
    }

    // until 2026.52.3 MARIADB ran on the file without a word, so its listings are there
    @Test
    void aFileLeftFromMariadbIsNamed() throws Exception {
        Path file = Files.createFile(dir.resolve("auctions.db"));
        assertEquals(AuctionDatabase.Type.MYSQL, AuctionDatabase.typeOf("MARIADB", file.toFile(), logger));
        verify(logger).warning(contains("auctions.db"));
    }

    @Test
    void anUnknownTypeIsNamedAndStaysOnTheFile() {
        File file = dir.resolve("auctions.db").toFile();
        assertEquals(AuctionDatabase.Type.SQLITE, AuctionDatabase.typeOf("postgres", file, logger));
        verify(logger).severe(contains("'postgres'"));
    }
}
