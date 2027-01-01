package io.agentlink.infrastructure;

import io.agentlink.domain.TaskNodeSpec;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Captures an objective, bounded summary of the shared workspace directory when a runtime core
 * is interrupted mid-task so the successor core can inspect on-disk progress before continuing.
 */
@Component
public class WorkspaceStateInspector {
    private static final int MAX_SUMMARY_CHARS = 2_000;
    private static final long GIT_TIMEOUT_SECONDS = 3L;

    private final CliExecutionPolicy policy;

    public WorkspaceStateInspector(CliExecutionPolicy policy) {
        this.policy = policy;
    }

    public String summarize(TaskNodeSpec task) {
        if (policy == null || task == null) {
            return "";
        }
        Path workdir;
        try {
            workdir = policy.workingDirectory(task);
        } catch (RuntimeException invalid) {
            return "";
        }
        String gitStatus = runGit(workdir, "status", "--short");
        if (gitStatus != null) {
            String diffStat = runGit(workdir, "diff", "--stat");
            StringBuilder summary = new StringBuilder();
            summary.append("git status --short:\n")
                    .append(gitStatus.isBlank() ? "(clean working tree)" : gitStatus);
            if (diffStat != null && !diffStat.isBlank()) {
                summary.append("\ngit diff --stat:\n").append(diffStat);
            }
            return truncate(summary.toString());
        }
        return truncate(listWorkspaceFiles(workdir));
    }

    private String runGit(Path workdir, String... gitArgs) {
        List<String> command = new java.util.ArrayList<>();
        command.add("git");
        command.add("-C");
        command.add(workdir.toString());
        command.addAll(List.of(gitArgs));
        try {
            Process process = new ProcessBuilder(command)
                    .directory(workdir.toFile())
                    .redirectErrorStream(false)
                    .start();
            process.getOutputStream().close();
            byte[] stdout = process.getInputStream().readAllBytes();
            process.getErrorStream().transferTo(java.io.OutputStream.nullOutputStream());
            if (!process.waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            if (process.exitValue() != 0) {
                return null;
            }
            return new String(stdout, StandardCharsets.UTF_8).trim();
        } catch (IOException | InterruptedException failure) {
            if (failure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return null;
        }
    }

    private String listWorkspaceFiles(Path workdir) {
        try (var stream = Files.walk(workdir, 3)) {
            List<String> files = stream
                    .filter(Files::isRegularFile)
                    .map(workdir::relativize)
                    .map(Path::toString)
                    .filter(rel -> !rel.startsWith(".git/") && !rel.equals(".git"))
                    .sorted(Comparator.naturalOrder())
                    .limit(30)
                    .map(rel -> {
                        try {
                            return rel + " (" + Files.size(workdir.resolve(rel)) + " bytes)";
                        } catch (IOException ignored) {
                            return rel;
                        }
                    })
                    .collect(Collectors.toList());
            if (files.isEmpty()) {
                return "workspace files: (empty)";
            }
            return "workspace files:\n" + String.join("\n", files);
        } catch (IOException failure) {
            return "";
        }
    }

    private String truncate(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String trimmed = text.trim();
        if (trimmed.length() <= MAX_SUMMARY_CHARS) {
            return trimmed;
        }
        return trimmed.substring(0, MAX_SUMMARY_CHARS) + "\n...[workspace summary truncated]";
    }
}
