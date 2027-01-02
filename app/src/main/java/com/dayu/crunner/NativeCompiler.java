package com.dayu.crunner;

import android.content.Context;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

final class NativeCompiler {
    private NativeCompiler() {}

    static synchronized File prepare(Context context) throws IOException {
        File root = new File(context.getFilesDir(), "tcc");
        File marker = new File(root, ".ready-7");
        if (marker.isFile()) return root;
        deleteTree(root);
        copyTree(context, "tcc", root);
        restoreCaseHeaders(context, root);
        if (!marker.createNewFile()) throw new IOException("Could not initialize compiler runtime");
        return root;
    }

    static Session start(Context context, String source) throws IOException {
        File root = prepare(context);
        File work = new File(context.getFilesDir(), "run");
        if (!work.isDirectory() && !work.mkdir()) throw new IOException("Could not create working directory");
        File sourceFile = new File(work, "active.c");
        try (FileOutputStream stream = new FileOutputStream(sourceFile)) {
            stream.write(source.getBytes(StandardCharsets.UTF_8));
        }
        File compiler = new File(context.getApplicationInfo().nativeLibraryDir, "libtcc.so");
        if (!compiler.canExecute()) throw new IOException("Packaged TinyCC is unavailable or not executable");
        File include = new File(root, "include");
        File lib = new File(root, "lib");
        NativeHttps https = null;
        try { https = new NativeHttps(); } catch (IOException ignored) {}
        try {
            ArrayList<String> command = new ArrayList<>();
            Collections.addAll(command, compiler.getAbsolutePath(), "-I" + include,
                    "-I" + new File(include, "aarch64-linux-android"), "-B" + lib,
                    "-L" + lib, "-L/system/lib64", "-lm", "-ldl");
            if (https != null) command.add("-D__FEIYU_HTTP_SOCKET=\"" + https.socketName + "\"");
            Collections.addAll(command, new File(lib, "console.c").getAbsolutePath(), "-run", sourceFile.getName());
            String[] args = command.toArray(new String[0]);
            try {
                System.loadLibrary("pty");
                int[] handles = new int[3];
                openPty(args, work.getAbsolutePath(), handles);
                return new Session(handles, https);
            } catch (IOException | LinkageError unavailable) {
                Process process = new ProcessBuilder(args).directory(work).redirectErrorStream(true).start();
                return new Session(process, https);
            }
        } catch (IOException | RuntimeException | LinkageError error) {
            if (https != null) https.close();
            throw error;
        }
    }

    static final class Session {
        final InputStream output;
        private final OutputStream input;
        private final Process pipe;
        private final int pid;
        private final NativeHttps https;
        private boolean exited;

        Session(int[] handles, NativeHttps https) {
            this.https = https;
            pid = handles[0];
            pipe = null;
            ParcelFileDescriptor reader = ParcelFileDescriptor.adoptFd(handles[1]);
            output = new InputStream() {
                @Override public int read() throws IOException {
                    byte[] one = new byte[1];
                    return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
                }
                @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                    if (length == 0) return 0;
                    return readPty(reader.getFd(), bytes, offset, length);
                }
                @Override public void close() throws IOException { reader.close(); }
            };
            input = new ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.adoptFd(handles[2]));
        }

        Session(Process pipe, NativeHttps https) {
            this.https = https;
            this.pipe = pipe;
            pid = 0;
            output = pipe.getInputStream();
            input = pipe.getOutputStream();
        }

        boolean usesPty() { return pipe == null; }

        void send(String line) throws IOException {
            input.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            input.flush();
        }

        synchronized void stop() {
            if (exited) return;
            if (usesPty()) stopPty(pid);
            else pipe.destroyForcibly();
            if (https != null) https.close();
        }

        int await() throws IOException, InterruptedException {
            try {
                if (!usesPty()) return pipe.waitFor();
                waitPty(pid, false);
                synchronized (this) {
                    stopPty(pid); // Give the PTY EOF if descendants retained the slave.
                    try { return waitPty(pid, true); }
                    finally { exited = true; }
                }
            } finally {
                synchronized (this) { exited = true; }
                if (https != null) https.close();
                closeInput();
            }
        }

        private void closeInput() {
            try { input.close(); } catch (IOException ignored) {}
        }
    }

    private static native void openPty(String[] args, String directory, int[] handles) throws IOException;
    private static native int readPty(int fd, byte[] bytes, int offset, int length) throws IOException;
    private static native void stopPty(int pid);
    private static native int waitPty(int pid, boolean reap) throws IOException;

    private static void copyTree(Context context, String assetPath, File target) throws IOException {
        String[] children = context.getAssets().list(assetPath);
        if (children == null || children.length == 0) {
            try (InputStream in = context.getAssets().open(assetPath); FileOutputStream out = new FileOutputStream(target)) {
                byte[] buffer = new byte[32768];
                int count;
                while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
            }
            return;
        }
        if (!target.isDirectory() && !target.mkdir()) throw new IOException("Could not create " + target);
        for (String child : children) copyTree(context, assetPath + "/" + child, new File(target, child));
    }

    private static void restoreCaseHeaders(Context context, File root) throws IOException {
        String prefix = root.getCanonicalPath() + File.separator;
        int count = 0;
        try (ZipInputStream zip = new ZipInputStream(context.getAssets().open("tcc-case-headers.zip"))) {
            byte[] buffer = new byte[8192];
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                File target = new File(root, entry.getName());
                if (entry.isDirectory() || !entry.getName().startsWith("include/linux/") ||
                        !entry.getName().endsWith(".h") || !target.getCanonicalPath().startsWith(prefix) ||
                        !target.getParentFile().isDirectory() || ++count > 8) {
                    throw new IOException("Invalid bundled compiler header path");
                }
                int bytes = 0;
                try (FileOutputStream stream = new FileOutputStream(target)) {
                    for (int n; (n = zip.read(buffer)) != -1;) {
                        if ((bytes += n) > 65536) throw new IOException("Bundled compiler header exceeds size limit");
                        stream.write(buffer, 0, n);
                    }
                }
                zip.closeEntry();
            }
        }
        if (count != 8) throw new IOException("Incomplete bundled compiler headers");
    }

    private static void deleteTree(File file) throws IOException {
        if (!file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        if (!file.delete()) throw new IOException("Could not remove " + file);
    }
}
