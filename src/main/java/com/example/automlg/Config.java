package com.example.automlg;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

// Semua setting, disimpan di config/automlg.properties
public class Config {
    boolean enabled = true;
    boolean ground = true;
    boolean elytra = true;
    boolean pickup = true;
    boolean borrow = true;
    boolean restore = true;
    boolean mouseLock = true;
    int predictRange = 10;   // blok
    int lockRange = 10;      // blok
    int speed = 6;

    private static Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("automlg.properties");
    }

    void load() {
        if (!Files.exists(file())) return;
        Properties p = new Properties();
        try (Reader reader = Files.newBufferedReader(file())) {
            p.load(reader);
        } catch (IOException | IllegalArgumentException e) {
            return; // file rusak: pakai default
        }
        enabled = bool(p, "enabled", enabled);
        ground = bool(p, "ground", ground);
        elytra = bool(p, "elytra", elytra);
        pickup = bool(p, "pickup", pickup);
        borrow = bool(p, "borrow", borrow);
        restore = bool(p, "restore", restore);
        mouseLock = bool(p, "mouseLock", mouseLock);
        predictRange = number(p, "predictRange", predictRange);
        lockRange = number(p, "lockRange", lockRange);
        speed = number(p, "speed", speed);
    }

    void save() {
        Properties p = new Properties();
        p.setProperty("enabled", String.valueOf(enabled));
        p.setProperty("ground", String.valueOf(ground));
        p.setProperty("elytra", String.valueOf(elytra));
        p.setProperty("pickup", String.valueOf(pickup));
        p.setProperty("borrow", String.valueOf(borrow));
        p.setProperty("restore", String.valueOf(restore));
        p.setProperty("mouseLock", String.valueOf(mouseLock));
        p.setProperty("predictRange", String.valueOf(predictRange));
        p.setProperty("lockRange", String.valueOf(lockRange));
        p.setProperty("speed", String.valueOf(speed));
        try (Writer writer = Files.newBufferedWriter(file())) {
            p.store(writer, "Auto MLG");
        } catch (IOException e) {
            System.err.println("Auto MLG: gagal simpan setting: " + e.getMessage());
        }
    }

    private static boolean bool(Properties p, String key, boolean fallback) {
        return Boolean.parseBoolean(p.getProperty(key, String.valueOf(fallback)));
    }

    // angka slider, selalu 1-10
    private static int number(Properties p, String key, int fallback) {
        try {
            return Math.max(1, Math.min(10, Integer.parseInt(p.getProperty(key, String.valueOf(fallback)))));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
