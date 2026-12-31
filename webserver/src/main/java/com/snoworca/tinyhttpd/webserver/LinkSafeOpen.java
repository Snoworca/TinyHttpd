package com.snoworca.tinyhttpd.webserver;

import java.io.Closeable;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Array;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.channels.FileChannel;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Opens a file that was found inside a root so that a symbolic link put on its path in the meantime cannot lead outside.
 * Three ways, the first one available:
 * <ul>
 * <li>Android: open, then ask the kernel which file the descriptor holds;</li>
 * <li>JVMs with {@code SecureDirectoryStream} (Linux): walk down from the root without following any link. Every
 * directory on the way must be readable;</li>
 * <li>elsewhere (macOS, Windows): open, then resolve the path again. Two swaps within one request can still win.</li>
 * </ul>
 * The first two use reflection: the platform classes are missing on the other platforms.
 */
final class LinkSafeOpen {

    private static final Opener OPENER = choose();

    private LinkSafeOpen() {
    }

    /** One way to open a file. */
    private interface Opener {

        FileChannel open(String root, File file) throws IOException;
    }

    /** @return whether no timing can lead outside the root here */
    static boolean isAtomic() {
        return !(OPENER instanceof Recheck);
    }

    /**
     * @param root canonical path of the root
     * @param file a canonical file under the root
     * @return a channel reading the file; the caller closes it
     * @throws IOException if it cannot be opened or a link leads elsewhere
     */
    static FileChannel open(String root, File file) throws IOException {
        return OPENER.open(root, file);
    }

    /** @return whether the canonical path is the root or lies under it */
    static boolean isInside(String root, String path) {
        return path.equals(root) || path.startsWith(root.endsWith(File.separator) ? root : root + File.separator);
    }

    private static Opener choose() {
        try {
            return new DescriptorPath();
        } catch (ReflectiveOperationException notAndroid) {
            // next
        }
        try {
            Walk walk = new Walk();
            if (walk.isSupported()) {
                return walk;
            }
        } catch (ReflectiveOperationException noNio) {
            // next
        }
        return new Recheck();
    }

    private static IOException replaced(File file) {
        return new IOException("file was replaced by a link while opening: " + file.getName());
    }

    private static Object call(Method method, Object target, Object... args) throws IOException {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw new IOException(cause);
        } catch (IllegalAccessException e) {
            throw new IOException(e);
        }
    }

    /** Opens, checks what was opened, and closes it again if the check fails. */
    private abstract static class OpenThenCheck implements Opener {

        @Override
        public final FileChannel open(String root, File file) throws IOException {
            RandomAccessFile opened = new RandomAccessFile(file, "r");
            boolean safe = false;
            try {
                safe = isSafe(root, file, opened.getFD());
            } finally {
                if (!safe) {
                    opened.close();
                }
            }
            if (!safe) {
                throw replaced(file);
            }
            return opened.getChannel();
        }

        abstract boolean isSafe(String root, File file, FileDescriptor opened) throws IOException;
    }

    private static final class Recheck extends OpenThenCheck {

        @Override
        boolean isSafe(String root, File file, FileDescriptor opened) throws IOException {
            return file.getCanonicalPath().equals(file.getPath());
        }
    }

    private static final class DescriptorPath extends OpenThenCheck {

        private final Method dup;

        private final Method getFd;

        private final Method readlink;

        DescriptorPath() throws ReflectiveOperationException {
            Class<?> parcel = Class.forName("android.os.ParcelFileDescriptor");
            dup = parcel.getMethod("dup", FileDescriptor.class);
            getFd = parcel.getMethod("getFd");
            readlink = Class.forName("android.system.Os").getMethod("readlink", String.class);
        }

        @Override
        boolean isSafe(String root, File file, FileDescriptor opened) throws IOException {
            Closeable copy = (Closeable) call(dup, null, opened);
            try {
                return isInside(root, (String) call(readlink, null, "/proc/self/fd/" + call(getFd, copy)));
            } finally {
                copy.close();
            }
        }
    }

    private static final class Walk implements Opener {

        private final Class<?> secureStream = Class.forName("java.nio.file.SecureDirectoryStream");

        private final Class<?> path = Class.forName("java.nio.file.Path");

        private final Method toPath = File.class.getMethod("toPath");

        private final Method openRoot = Class.forName("java.nio.file.Files").getMethod("newDirectoryStream", path);

        private final Method openDirectory;

        private final Method openFile;

        private final Object noFollow;

        private final Set<Object> readNoFollow = new HashSet<Object>();

        private final Object noAttributes = Array.newInstance(
                Class.forName("java.nio.file.attribute.FileAttribute"), 0);

        Walk() throws ReflectiveOperationException {
            Class<?> linkOption = Class.forName("java.nio.file.LinkOption");
            Object option = linkOption.getField("NOFOLLOW_LINKS").get(null);
            noFollow = Array.newInstance(linkOption, 1);
            Array.set(noFollow, 0, option);
            Collections.addAll(readNoFollow, option,
                    Class.forName("java.nio.file.StandardOpenOption").getField("READ").get(null));
            openDirectory = secureStream.getMethod("newDirectoryStream", Object.class, noFollow.getClass());
            openFile = secureStream.getMethod("newByteChannel", Object.class, Set.class, noAttributes.getClass());
        }

        boolean isSupported() {
            try {
                Closeable stream = (Closeable) call(openRoot, null, toPath(File.separator));
                try {
                    return secureStream.isInstance(stream);
                } finally {
                    stream.close();
                }
            } catch (IOException e) {
                return false;
            }
        }

        private Object toPath(String name) throws IOException {
            return call(toPath, new File(name));
        }

        @Override
        public FileChannel open(String root, File file) throws IOException {
            if (!isInside(root, file.getPath())) {
                throw replaced(file);
            }
            String[] names = file.getPath().substring(root.length()).split(File.separator);
            Closeable directory = (Closeable) call(openRoot, null, toPath(root));
            try {
                for (int i = 0; i < names.length - 1; i++) {
                    if (!names[i].isEmpty()) {
                        Closeable parent = directory;
                        directory = (Closeable) call(openDirectory, parent, toPath(names[i]), noFollow);
                        parent.close();
                    }
                }
                return (FileChannel) call(openFile, directory, toPath(names[names.length - 1]), readNoFollow,
                        noAttributes);
            } finally {
                directory.close();
            }
        }
    }
}
