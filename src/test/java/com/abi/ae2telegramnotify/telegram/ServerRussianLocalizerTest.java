package com.abi.ae2telegramnotify.telegram;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ServerRussianLocalizerTest {

    @TempDir
    Path tempDir;

    @Test
    void formatTemplateHandlesSequentialAndPositionalArgs() {
        assertEquals("Стальной слиток", ServerRussianLocalizer.formatTemplate("%s слиток", new Object[]{"Стальной"}));
        assertEquals("Слиток (Сталь)", ServerRussianLocalizer.formatTemplate("%2$s (%1$s)", new Object[]{"Сталь", "Слиток"}));
        assertEquals("100% чистый", ServerRussianLocalizer.formatTemplate("100%% чистый", new Object[0]));
    }

    @Test
    void readsRuLangFromModJarAndJson() throws Exception {
        Path jar = tempDir.resolve("sample-mod.jar");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(jar.toFile()))) {
            zos.putNextEntry(new ZipEntry("assets/ae2/lang/ru_ru.json"));
            zos.write("{\"item.ae2.logic_processor\":\"Логический процессор\"}".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("assets/ae2/lang/en_us.json"));
            zos.write("{\"item.ae2.logic_processor\":\"Logic Processor\"}".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }

        Map<String, String> map = new HashMap<>();
        int count = ServerRussianLocalizer.readArchiveRuLang(jar, map);
        assertEquals(1, count);
        assertEquals("Логический процессор", map.get("item.ae2.logic_processor"));

        // Custom JSON overrides archive values
        String override = "{\"item.ae2.logic_processor\":\"Свой процессор\"}";
        ServerRussianLocalizer.parseJsonInto(new ByteArrayInputStream(override.getBytes(StandardCharsets.UTF_8)), map);
        assertEquals("Свой процессор", map.get("item.ae2.logic_processor"));
    }
}
