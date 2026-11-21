package dev.plump.emulator;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Conservative, read-only branch/ancestor retention assessment.
 * No deletion API exists: current HEADs, their ancestors and the previous
 * rollback slots cannot safely be rewritten using a count-only heuristic.
 */
final class VirtualSdRetentionPlanner {
    static final class Plan {
        final int branches;
        final int generations;
        final int parents;
        final int unresolvedDependencies;
        final boolean busy;
        final boolean deletionAllowed;
        final int deletions;
        Plan(int branches, int generations, int parents, int unresolvedDependencies, boolean busy) {
            this.branches = branches;
            this.generations = generations;
            this.parents = parents;
            this.unresolvedDependencies = unresolvedDependencies;
            this.busy = busy;
            this.deletionAllowed = false; // Never authorize physical deletion.
            this.deletions = 0;
        }
    }

    private VirtualSdRetentionPlanner() { }

    static Plan inspect(Path gameRoot) throws IOException {
        if (gameRoot == null || Files.isSymbolicLink(gameRoot) ||
                !Files.isDirectory(gameRoot, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Untrusted retention root");
        int branches = 0, generations = 0, parents = 0, unknown = 0;
        boolean busy = false;
        Set<String> existing = new HashSet<>();
        Map<String, String> dependencies = new HashMap<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(gameRoot)) {
            for (Path location : entries) {
                if (Files.isSymbolicLink(location))
                    throw new IOException("Retention encountered a symlink");
                String name = location.getFileName().toString();
                if ("canonical".equals(name)) {
                    Scope scope = inspectBranch(location, "canonical", existing, dependencies);
                    branches++; generations += scope.generations; unknown += scope.unknown;
                    busy |= scope.busy;
                } else if ("branches".equals(name)) {
                    requireDirectory(location);
                    try (DirectoryStream<Path> forks = Files.newDirectoryStream(location)) {
                        for (Path fork : forks) {
                            if (Files.isSymbolicLink(fork) ||
                                    !fork.getFileName().toString().startsWith("branch-"))
                                throw new IOException("Retention encountered an unknown branch entry");
                            String id = fork.getFileName().toString().substring(7);
                            if (!isUuid(id)) throw new IOException("Unrecognized branch UUID");
                            Scope scope = inspectBranch(fork, id, existing, dependencies);
                            branches++; generations += scope.generations; unknown += scope.unknown;
                            busy |= scope.busy;
                        }
                    }
                } else if ("exports".equals(name) || "backups".equals(name)) {
                    requireDirectory(location);
                    try (DirectoryStream<Path> snapshots = Files.newDirectoryStream(location)) {
                        for (Path exported : snapshots) {
                            if (Files.isSymbolicLink(exported))
                                throw new IOException("Retention found a linked backup");
                            // Published exports and incomplete stages are both
                            // preservation dependencies until their source
                            // lineage and user retention policy are resolved.
                            unknown++;
                        }
                    }
                } else unknown++;
            }
        }
        for (String reference : dependencies.values()) {
            if ("none".equals(reference)) continue;
            parents++;
            if (!existing.contains(reference)) unknown++;
        }
        return new Plan(branches, generations, parents, unknown, busy);
    }

    private static final class Scope {
        int generations;
        int unknown;
        boolean busy;
    }

    private static Scope inspectBranch(Path root, String branch,
            Set<String> existing, Map<String,String> references) throws IOException {
        requireDirectory(root);
        Scope scope = new Scope();
        Path generations = root.resolve("generations");
        if (!Files.isDirectory(generations, LinkOption.NOFOLLOW_LINKS)) {
            scope.unknown++;
            return scope;
        }
        for (String entry : new String[]{"PENDING_TRANSACTION.vsd", "quarantine", "working"}) {
            Path path = root.resolve(entry);
            if (Files.isSymbolicLink(path)) throw new IOException("Retention path is a symlink");
            if ("PENDING_TRANSACTION.vsd".equals(entry)) {
                if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) scope.unknown++;
            } else if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                requireDirectory(path);
                try (DirectoryStream<Path> contents = Files.newDirectoryStream(path)) {
                    if (contents.iterator().hasNext()) scope.unknown++;
                }
            }
        }
        Path lock = root.resolve("ACTIVE.lock");
        if (Files.exists(lock, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(lock)) throw new IOException("Retention lock is a symlink");
            try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                try (FileLock lease = channel.tryLock()) {
                    if (lease == null) scope.busy = true;
                } catch (OverlappingFileLockException held) { scope.busy = true; }
            }
        }
        if (!Files.exists(root.resolve("HEAD.0"), LinkOption.NOFOLLOW_LINKS) &&
                !Files.exists(root.resolve("HEAD.1"), LinkOption.NOFOLLOW_LINKS))
            scope.unknown++;
        try (DirectoryStream<Path> children = Files.newDirectoryStream(generations)) {
            for (Path folder : children) {
                if (Files.isSymbolicLink(folder) ||
                        !folder.getFileName().toString().startsWith("gen-"))
                    throw new IOException("Retention found an unknown generation");
                requireDirectory(folder);
                Path manifest = folder.resolve("manifest.vsd");
                if (Files.isSymbolicLink(manifest) ||
                        !Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS) ||
                        Files.size(manifest) > 16 * 1024) {
                    scope.unknown++;
                    continue;
                }
                Map<String,String> fields = new HashMap<>();
                for (String line : Files.readAllLines(manifest)) {
                    int sep = line.indexOf('=');
                    if (sep > 0 && !fields.containsKey(line.substring(0, sep)))
                        fields.put(line.substring(0,sep), line.substring(sep+1));
                }
                String id = fields.get("generation_id");
                String declaredBranch = fields.get("branch_id");
                String parentBranch = fields.get("parent_branch_id");
                String parentId = fields.get("parent_generation_id");
                if (!isUuid(id) || !folder.getFileName().toString().equals("gen-" + id) ||
                        !branch.equals(declaredBranch) || parentBranch == null || parentId == null) {
                    scope.unknown++;
                    continue;
                }
                String reference = branch + ":" + id;
                if (!existing.add(reference)) throw new IOException("Duplicate generation identity");
                references.put(reference, "none".equals(parentBranch) && "none".equals(parentId) ?
                        "none" : parentBranch + ":" + parentId);
                scope.generations++;
            }
        }
        return scope;
    }

    private static void requireDirectory(Path path) throws IOException {
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Untrusted retention directory");
    }
    private static boolean isUuid(String id) {
        try { return id != null && java.util.UUID.fromString(id).toString().equals(id); }
        catch (IllegalArgumentException invalid) { return false; }
    }
}
