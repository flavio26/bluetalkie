package com.flavio26.bluetalkie;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Properties;

/** Ajustes del walkie de PC en %APPDATA%\BlueTalkie\prefs.properties. */
final class DeskPrefs {
    private final File file;
    private final Properties p = new Properties();

    DeskPrefs(File dir) {
        dir.mkdirs();
        file = new File(dir, "prefs.properties");
        if (file.exists()) {
            try (InputStream in = new FileInputStream(file)) { p.load(in); } catch (Throwable ignored) {}
        }
    }

    synchronized String get(String k, String def) { return p.getProperty(k, def); }
    synchronized int getInt(String k, int def) { try { return Integer.parseInt(p.getProperty(k)); } catch (Throwable e) { return def; } }
    synchronized boolean getBool(String k, boolean def) { String v = p.getProperty(k); return v == null ? def : Boolean.parseBoolean(v); }

    synchronized DeskPrefs put(String k, Object v) { p.setProperty(k, String.valueOf(v)); return this; }

    synchronized void save() {
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        try (OutputStream out = new FileOutputStream(tmp)) { p.store(out, "BlueTalkie PC"); }
        catch (Throwable e) { return; }
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file); }
    }
}
