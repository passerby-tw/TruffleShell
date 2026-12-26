package org.espressh.bootstrap.fs;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.util.Objects;
import java.util.Set;

/**
 * Guest-side {@link PosixFileAttributeView} backed by TruffleFile substitutions
 * on the Host runtime.
 */
public final class PosixFileAttributeViewImpl implements PosixFileAttributeView {
    private static final LinkOption[] NO_FOLLOW = {LinkOption.NOFOLLOW_LINKS};
    private static final LinkOption[] FOLLOW = {};

    private final Path path;
    private final boolean followLinks;

    public PosixFileAttributeViewImpl(Path path, boolean followLinks) {
        this.path = Objects.requireNonNull(path);
        this.followLinks = followLinks;
    }

    @Override
    public String name() {
        return "posix";
    }

    @Override
    public PosixFileAttributes readAttributes() throws IOException {
        return Files.readAttributes(path, PosixFileAttributes.class, followLinks ? FOLLOW : NO_FOLLOW);
    }

    @Override
    public void setTimes(FileTime lastModifiedTime, FileTime lastAccessTime, FileTime createTime)
            throws IOException {
        BasicFileAttributeView basic = Files.getFileAttributeView(
                path, BasicFileAttributeView.class, followLinks ? FOLLOW : NO_FOLLOW);
        if (basic == null) {
            throw new UnsupportedOperationException("basic view is not supported");
        }
        basic.setTimes(lastModifiedTime, lastAccessTime, createTime);
    }

    @Override
    public void setPermissions(Set<PosixFilePermission> perms) throws IOException {
        Objects.requireNonNull(perms);
        if (!followLinks) {
            throw new UnsupportedOperationException("setPermissions with NOFOLLOW_LINKS is not supported");
        }
        Files.setPosixFilePermissions(path, perms);
    }

    @Override
    public UserPrincipal getOwner() throws IOException {
        return readAttributes().owner();
    }

    @Override
    public void setOwner(UserPrincipal owner) throws IOException {
        Objects.requireNonNull(owner);
        throw new UnsupportedOperationException("setOwner is not supported");
    }

    @Override
    public void setGroup(GroupPrincipal group) throws IOException {
        Objects.requireNonNull(group);
        throw new UnsupportedOperationException("setGroup is not supported");
    }

    public static final class Attributes implements PosixFileAttributes {
        private final long lastModifiedMillis;
        private final long lastAccessMillis;
        private final long creationMillis;
        private final boolean regularFile;
        private final boolean directory;
        private final boolean symbolicLink;
        private final boolean other;
        private final long size;
        private final UserPrincipal owner;
        private final GroupPrincipal group;
        private final Set<PosixFilePermission> permissions;

        public Attributes(
                long lastModifiedMillis,
                long lastAccessMillis,
                long creationMillis,
                boolean regularFile,
                boolean directory,
                boolean symbolicLink,
                boolean other,
                long size,
                String ownerName,
                String groupName,
                Set<PosixFilePermission> permissions) {
            this.lastModifiedMillis = lastModifiedMillis;
            this.lastAccessMillis = lastAccessMillis;
            this.creationMillis = creationMillis;
            this.regularFile = regularFile;
            this.directory = directory;
            this.symbolicLink = symbolicLink;
            this.other = other;
            this.size = size;
            this.owner = ownerName == null ? null : new NamedPrincipal(ownerName);
            this.group = groupName == null ? null : new NamedPrincipal(groupName);
            this.permissions = permissions;
        }

        @Override public FileTime lastModifiedTime() { return FileTime.fromMillis(lastModifiedMillis); }
        @Override public FileTime lastAccessTime() { return FileTime.fromMillis(lastAccessMillis); }
        @Override public FileTime creationTime() { return FileTime.fromMillis(creationMillis); }
        @Override public boolean isRegularFile() { return regularFile; }
        @Override public boolean isDirectory() { return directory; }
        @Override public boolean isSymbolicLink() { return symbolicLink; }
        @Override public boolean isOther() { return other; }
        @Override public long size() { return size; }
        @Override public Object fileKey() { return null; }
        @Override public UserPrincipal owner() { return owner; }
        @Override public GroupPrincipal group() { return group; }
        @Override public Set<PosixFilePermission> permissions() { return permissions; }
    }

    public static final class NamedPrincipal implements GroupPrincipal {
        private final String name;

        public NamedPrincipal(String name) {
            this.name = name;
        }

        @Override public String getName() { return name; }
        @Override public String toString() { return name; }
        @Override public int hashCode() { return Objects.hashCode(name); }
        @Override public boolean equals(Object other) {
            return this == other
                    || (other instanceof NamedPrincipal np && Objects.equals(name, np.name));
        }
    }
}
