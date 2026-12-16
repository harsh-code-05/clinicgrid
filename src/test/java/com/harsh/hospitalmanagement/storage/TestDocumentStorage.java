package com.harsh.hospitalmanagement.storage;

import com.sun.jna.Platform;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Cross-platform test-only document storage fixture helper.
 *
 * <p>On Windows, this preserves the production {@link DocumentStorage#createFilesystemStorage} path backed
 * by {@code WindowsPrivateFiles} and restricted Windows DACLs. On POSIX platforms (such as Linux CI),
 * it provides a real on-disk encrypted {@link FilesystemDocumentStorage} backed by strict POSIX private
 * directory/file permissions and symlink-resistant path confinement.
 */
public final class TestDocumentStorage {

    private static final Set<PosixFilePermission> OWNER_RWX = EnumSet.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE
    );
    private static final Set<PosixFilePermission> OWNER_RW = EnumSet.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE
    );
    private static final FileAttribute<Set<PosixFilePermission>> OWNER_RWX_ATTR =
            PosixFilePermissions.asFileAttribute(OWNER_RWX);
    private static final FileAttribute<Set<PosixFilePermission>> OWNER_RW_ATTR =
            PosixFilePermissions.asFileAttribute(OWNER_RW);
    private static final int POSIX_GROUP_OR_OTHERS_MASK = 077;

    private TestDocumentStorage() {
    }

    /**
     * Creates (if needed) and restricts a private storage directory for the current platform.
     */
    public static Path createProtectedDirectory(Path path) throws IOException {
        Objects.requireNonNull(path, "Protected directory path is required");
        Path normalized = path.toAbsolutePath().normalize();
        if (Platform.isWindows()) {
            Files.createDirectories(normalized);
            BasicFileAttributes attrs = Files.readAttributes(
                    normalized, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
                throw new IOException("Protected storage path must be a regular directory: " + normalized);
            }
            MultipartStagingManager.setRestrictedWindowsDacl(normalized);
            return normalized;
        }
        createPosixProtectedDirectory(normalized);
        return normalized;
    }

    /**
     * Creates an isolated test {@link DocumentStorage} using Windows ACLs on Windows and strict POSIX
     * private filesystem storage on Linux/macOS.
     */
    public static DocumentStorage createFilesystemStorage(
            Path root,
            MasterKeyProvider keys,
            Supplier<UUID> versions
    ) throws IOException {
        Objects.requireNonNull(root, "Storage root is required");
        Objects.requireNonNull(keys, "Master key provider is required");
        Objects.requireNonNull(versions, "Version supplier is required");
        if (Platform.isWindows()) {
            return DocumentStorage.createFilesystemStorage(root, keys, versions);
        }
        return new FilesystemDocumentStorage(new PosixTestPrivateFiles(root), keys, versions);
    }

    /**
     * Writes bytes to a test fixture file while preserving owner-only private permissions on POSIX.
     */
    public static void writeProtectedFile(Path path, byte[] bytes) throws IOException {
        Objects.requireNonNull(path, "Protected file path is required");
        Objects.requireNonNull(bytes, "Protected file content is required");
        Path normalized = path.toAbsolutePath().normalize();
        if (Platform.isWindows()) {
            Files.write(normalized, bytes);
            return;
        }
        if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
            BasicFileAttributes attrs = Files.readAttributes(
                    normalized, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
                throw new IOException("Protected storage entry must be a regular file: " + normalized);
            }
        }
        try (FileChannel channel = FileChannel.open(
                normalized,
                Set.of(
                        StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS
                ),
                OWNER_RW_ATTR
        )) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
        PosixFileAttributeView view = Files.getFileAttributeView(
                normalized, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view != null) {
            view.setPermissions(OWNER_RW);
        }
    }

    private static void createPosixProtectedDirectory(Path target) throws IOException {
        Path root = target.getRoot();
        if (root == null) {
            throw new IOException("Protected storage path must have a root: " + target);
        }
        Path current = root;
        for (int i = 0; i < target.getNameCount(); i++) {
            current = current.resolve(target.getName(i));
            try {
                BasicFileAttributes attrs = Files.readAttributes(
                        current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
                    throw new IOException("Protected storage ancestor is not a regular directory: " + current);
                }
            } catch (NoSuchFileException missing) {
                try {
                    Files.createDirectory(current, OWNER_RWX_ATTR);
                } catch (FileAlreadyExistsException race) {
                    BasicFileAttributes attrs = Files.readAttributes(
                            current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
                        throw new IOException("Protected storage ancestor is not a regular directory: " + current);
                    }
                }
            }
        }
        PosixFileAttributeView view = Files.getFileAttributeView(
                target, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view == null) {
            throw new IOException("POSIX file attributes are required on non-Windows test platforms");
        }
        view.setPermissions(OWNER_RWX);
        PosixFileAttributes finalAttrs = Files.readAttributes(
                target, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (finalAttrs.isSymbolicLink() || !finalAttrs.isDirectory()) {
            throw new IOException("Protected storage root must be a regular directory");
        }
        if ((posixMode(finalAttrs.permissions()) & POSIX_GROUP_OR_OTHERS_MASK) != 0) {
            throw new IOException("Protected storage directory failed to enforce owner-only POSIX mode");
        }
    }

    private static int posixMode(Set<PosixFilePermission> permissions) {
        int mode = 0;
        for (PosixFilePermission permission : permissions) {
            mode |= switch (permission) {
                case OWNER_READ -> 0400;
                case OWNER_WRITE -> 0200;
                case OWNER_EXECUTE -> 0100;
                case GROUP_READ -> 0040;
                case GROUP_WRITE -> 0020;
                case GROUP_EXECUTE -> 0010;
                case OTHERS_READ -> 0004;
                case OTHERS_WRITE -> 0002;
                case OTHERS_EXECUTE -> 0001;
            };
        }
        return mode;
    }

    private static final class PosixTestPrivateFiles implements PrivateFiles {

        private final Path root;
        private final UserPrincipal rootOwner;
        private final String volume;

        private PosixTestPrivateFiles(Path root) throws IOException {
            if (Platform.isWindows()) {
                throw new IllegalStateException("PosixTestPrivateFiles is for POSIX platforms only");
            }
            Objects.requireNonNull(root, "Storage root is required");
            if (!root.isAbsolute() || !root.equals(root.normalize())) {
                throw new IOException("Storage root must be absolute and normalized: " + root);
            }
            PosixFileAttributes attrs = requirePrivateDirectory(root, null);
            this.root = root;
            this.rootOwner = attrs.owner();
            String storeId;
            try {
                storeId = Files.getFileStore(root).name();
            } catch (IOException ignored) {
                storeId = "";
            }
            this.volume = storeId == null || storeId.isBlank() ? "posix-test" : "posix-test:" + storeId;
        }

        @Override
        public void writeNew(Path relative, byte[] bytes) throws IOException {
            if (bytes == null || bytes.length == 0) {
                throw new IOException("Private document payload cannot be empty");
            }
            Path target = resolveTarget(relative, true);
            boolean deleteOnFailure = false;
            try (FileChannel channel = FileChannel.open(
                    target,
                    Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                    OWNER_RW_ATTR
            )) {
                deleteOnFailure = true;
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
                PosixFileAttributes writtenAttrs = Files.readAttributes(
                        target, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                requirePrivateRegularFile(target, writtenAttrs);
                deleteOnFailure = false;
            } catch (IOException ex) {
                if (deleteOnFailure) {
                    try {
                        Files.deleteIfExists(target);
                    } catch (IOException cleanupEx) {
                        ex.addSuppressed(cleanupEx);
                    }
                }
                throw ex;
            }
        }

        @Override
        public byte[] read(Path relative, int maxBytes) throws IOException {
            if (maxBytes <= 0) {
                throw new IOException("maxBytes must be positive");
            }
            Path target = resolveTarget(relative, false);
            PosixFileAttributes attrs = Files.readAttributes(
                    target, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            requirePrivateRegularFile(target, attrs);
            long size = attrs.size();
            if (size <= 0 || size > maxBytes) {
                throw new IOException("Private file size out of allowed bounds: " + size);
            }
            try (FileChannel channel = FileChannel.open(
                    target,
                    Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
            )) {
                long channelSize = channel.size();
                if (channelSize <= 0 || channelSize > maxBytes) {
                    throw new IOException("Private file channel size out of allowed bounds: " + channelSize);
                }
                byte[] out = new byte[(int) channelSize];
                ByteBuffer buf = ByteBuffer.wrap(out);
                while (buf.hasRemaining()) {
                    int n = channel.read(buf);
                    if (n < 0) {
                        throw new IOException("Unexpected EOF while reading private file");
                    }
                }
                return out;
            }
        }

        @Override
        public boolean exists(Path relative) throws IOException {
            Path target;
            try {
                target = resolveTarget(relative, false);
            } catch (NoSuchFileException missingParent) {
                return false;
            }
            PosixFileAttributes attrs;
            try {
                attrs = Files.readAttributes(target, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException missing) {
                return false;
            }
            requirePrivateRegularFile(target, attrs);
            return true;
        }

        @Override
        public boolean delete(Path relative) throws IOException {
            Path target;
            try {
                target = resolveTarget(relative, false);
            } catch (NoSuchFileException missingParent) {
                return false;
            }
            PosixFileAttributes attrs;
            try {
                attrs = Files.readAttributes(target, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException missing) {
                return false;
            }
            requirePrivateRegularFile(target, attrs);
            return Files.deleteIfExists(target);
        }

        @Override
        public String volumeId() {
            return volume;
        }

        @Override
        public FileScanResult scanFiles(Path relativePrefix, String cursor, int maxEntries) throws IOException {
            if (maxEntries <= 0) {
                return FileScanResult.EMPTY;
            }
            Path cleanPrefix = validateRelativePath(relativePrefix);
            requirePrivateDirectory(root, rootOwner);
            Path start = root;
            for (int i = 0; i < cleanPrefix.getNameCount(); i++) {
                start = start.resolve(cleanPrefix.getName(i).toString());
                try {
                    requirePrivateDirectory(start, rootOwner);
                } catch (NoSuchFileException missing) {
                    return FileScanResult.EMPTY;
                }
            }
            List<FileEntry> collected = new ArrayList<>();
            collectRegularFiles(start, rootOwner, collected);
            collected.sort(Comparator.comparing(entry -> normalizeRelative(entry.relativePath())));

            List<FileEntry> page = new ArrayList<>(Math.min(maxEntries, collected.size()));
            boolean hasMore = false;
            String normalizedCursor = cursor == null || cursor.isBlank() ? null : cursor.replace('\\', '/');
            for (FileEntry entry : collected) {
                String key = normalizeRelative(entry.relativePath());
                if (normalizedCursor != null && key.compareTo(normalizedCursor) <= 0) {
                    continue;
                }
                if (page.size() < maxEntries) {
                    page.add(entry);
                } else {
                    hasMore = true;
                    break;
                }
            }
            String nextCursor = page.isEmpty() ? normalizedCursor : normalizeRelative(page.get(page.size() - 1).relativePath());
            return new FileScanResult(List.copyOf(page), hasMore ? nextCursor : null, hasMore);
        }

        private void collectRegularFiles(Path dir, UserPrincipal expectedOwner, List<FileEntry> collected)
                throws IOException {
            List<Path> children = new ArrayList<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
                for (Path child : stream) {
                    children.add(child);
                }
            }
            children.sort(Comparator.comparing(path -> path.getFileName().toString()));
            for (Path child : children) {
                PosixFileAttributes attrs;
                try {
                    attrs = Files.readAttributes(child, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                } catch (NoSuchFileException disappeared) {
                    continue;
                }
                if (attrs.isSymbolicLink()) {
                    throw new IOException("Private storage refuses symbolic links: " + child);
                }
                if (attrs.isDirectory()) {
                    requirePrivateDirectory(child, expectedOwner);
                    collectRegularFiles(child, expectedOwner, collected);
                } else {
                    requirePrivateRegularFile(child, attrs);
                    collected.add(new FileEntry(root.relativize(child), attrs.lastModifiedTime().toInstant()));
                }
            }
        }

        private Path resolveTarget(Path relative, boolean createMissingParents) throws IOException {
            Path clean = validateRelativePath(relative);
            requirePrivateDirectory(root, rootOwner);
            Path current = root;
            int last = clean.getNameCount() - 1;
            for (int i = 0; i < last; i++) {
                current = current.resolve(clean.getName(i).toString());
                if (createMissingParents) {
                    try {
                        requirePrivateDirectory(current, rootOwner);
                    } catch (NoSuchFileException missing) {
                        try {
                            Files.createDirectory(current, OWNER_RWX_ATTR);
                        } catch (FileAlreadyExistsException ignored) {
                            // Created concurrently by another test worker thread.
                        }
                        requirePrivateDirectory(current, rootOwner);
                    }
                } else {
                    requirePrivateDirectory(current, rootOwner);
                }
            }
            Path target = current.resolve(clean.getName(last).toString()).normalize();
            if (!target.startsWith(root) || target.equals(root)) {
                throw new IOException("Resolved path escapes storage root: " + relative);
            }
            return target;
        }

        private static Path validateRelativePath(Path relative) throws IOException {
            Objects.requireNonNull(relative, "Relative storage path is required");
            if (relative.isAbsolute() || relative.getNameCount() < 1) {
                throw new IOException("Storage path must be relative: " + relative);
            }
            String raw = relative.toString();
            if (raw.contains("\\") || !relative.equals(relative.normalize())) {
                throw new IOException("Storage path contains invalid segments: " + relative);
            }
            for (int i = 0; i < relative.getNameCount(); i++) {
                String segment = relative.getName(i).toString();
                if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                    throw new IOException("Storage path contains traversal segment: " + relative);
                }
            }
            return relative;
        }

        private static PosixFileAttributes requirePrivateDirectory(Path dir, UserPrincipal expectedOwner)
                throws IOException {
            PosixFileAttributes attrs = Files.readAttributes(
                    dir, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
                throw new IOException("Private storage path is not a regular directory: " + dir);
            }
            if ((posixMode(attrs.permissions()) & POSIX_GROUP_OR_OTHERS_MASK) != 0) {
                throw new IOException("Private directory exposes group or world POSIX permissions: " + dir);
            }
            if (expectedOwner != null && !attrs.owner().equals(expectedOwner)) {
                throw new IOException("Private directory has unexpected owner: " + dir);
            }
            return attrs;
        }

        private void requirePrivateRegularFile(Path file, PosixFileAttributes attrs) throws IOException {
            if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
                throw new IOException("Private storage entry is not a regular file: " + file);
            }
            if ((posixMode(attrs.permissions()) & POSIX_GROUP_OR_OTHERS_MASK) != 0) {
                throw new IOException("Private file exposes group or world POSIX permissions: " + file);
            }
            if (!attrs.owner().equals(rootOwner)) {
                throw new IOException("Private file has unexpected owner: " + file);
            }
        }

        private static String normalizeRelative(Path path) {
            return path.toString().replace('\\', '/');
        }
    }
}
