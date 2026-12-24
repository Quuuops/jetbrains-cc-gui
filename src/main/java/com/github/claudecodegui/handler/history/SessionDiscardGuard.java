package com.github.claudecodegui.handler.history;

import com.github.claudecodegui.handler.core.HandlerContext;
import com.github.claudecodegui.session.ClaudeSession;
import com.github.claudecodegui.util.FileAccessPolicy;
import com.github.claudecodegui.util.LineSeparatorUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Decides, from the transcripts on disk and not from what the webview claims, whether edits may
 * be rolled back. Every refusal is an {@link IllegalArgumentException} with a readable reason.
 * <p>
 * Only Claude records a history that can be verified. Other providers are still subject to the
 * path policy and to the content checks of the undo itself.
 */
public class SessionDiscardGuard {

    private static final List<String> OLD_TEXT_KEYS = List.of("old_string", "oldString", "old_str", "oldText");
    private static final List<String> NEW_TEXT_KEYS =
            List.of("new_string", "newString", "new_str", "newText", "content");

    private final HandlerContext context;
    private final SessionEditHistoryService history;

    public SessionDiscardGuard(HandlerContext context) {
        this.context = context;
        this.history = new SessionEditHistoryService(context);
    }

    /** A file about to be rolled back; {@code path} is already resolved and policy-checked. */
    public record Target(String path, String status, JsonArray operations) { }

    /** The session's edits as they were when the rollback was authorized. */
    private record Snapshot(List<JsonObject> records, Set<String> problems, Path transcript, String stamp) { }

    /** A permission to roll back, valid only while the session stays as it was. */
    public interface Authorization {
        /** Refuses unless the file's operations are exactly its latest recorded edits. */
        void verify(Target target);

        /** Must be repeated immediately before writing. */
        void recheck();
    }

    /**
     * @param claimedSessionId the session the request was made for, or null when it names none
     * @param batch            true when several files are discarded at once
     */
    public Authorization authorize(String claimedSessionId, boolean batch) {
        ClaudeSession session = this.requireIdleSession(claimedSessionId);
        boolean verifiable = "claude".equals(session.getProvider());
        Snapshot snapshot = verifiable ? this.load(session) : null;
        require(!batch || snapshot == null || !snapshot.problems().contains("shell"),
                "Shell or external tools ran; discard files one at a time");
        return new Authorization() {
            @Override
            public void verify(Target target) {
                if (snapshot != null) {
                    SessionDiscardGuard.this.verifyTarget(target, snapshot.records());
                }
            }

            @Override
            public void recheck() {
                require(SessionDiscardGuard.this.context.getSession() == session && !isBusy(session),
                        "The session changed or started running");
                require(snapshot == null || snapshot.stamp().equals(stamp(snapshot.transcript())),
                        "The session history changed");
            }
        };
    }

    /**
     * A rewind lets the CLI write files of its choosing, so every file the session is known to
     * have edited has to pass the path policy.
     */
    public void authorizeRewind(String claimedSessionId) {
        ClaudeSession session = this.requireIdleSession(claimedSessionId);
        require("claude".equals(session.getProvider()), "Rewind is only available for Claude sessions");
        for (JsonObject record : this.load(session).records()) {
            require(SessionEditHistoryService.isFailed(record) || this.history.isAccessible(record),
                    "This session edited sensitive files or files outside the project");
        }
    }

    private ClaudeSession requireIdleSession(String claimedSessionId) {
        ClaudeSession session = this.context.getSession();
        require(session != null && !isBusy(session), "Wait until the session has finished");
        require(claimedSessionId == null || claimedSessionId.equals(session.getSessionId()),
                "These changes belong to another session");
        return session;
    }

    private static boolean isBusy(ClaudeSession session) {
        return session.isBusy() || session.isLoading();
    }

    private Snapshot load(ClaudeSession session) {
        String sessionId = session.getSessionId();
        require(sessionId != null && sessionId.matches("[A-Za-z0-9_-]+"), "The session history is not available");
        try {
            Path transcript = this.history.findTranscript(sessionId);
            // Taken before reading, so that a write during the read is noticed later.
            String stamp = SessionEditHistoryService.stamp(transcript);
            JsonObject response = new JsonObject();
            SessionEditHistoryService.collect(transcript, response);
            Set<String> problems = new LinkedHashSet<>();
            response.getAsJsonArray("problems").forEach(problem -> problems.add(problem.getAsString()));
            require(problems.stream().allMatch("shell"::equals), "The edit history is incomplete");
            List<JsonObject> records = response.getAsJsonArray("records").asList().stream()
                    .map(JsonElement::getAsJsonObject).toList();
            return new Snapshot(records, problems, transcript, stamp);
        } catch (IOException | UncheckedIOException | JsonParseException | IllegalStateException e) {
            throw new IllegalArgumentException("The session history could not be read", e);
        }
    }

    private static String stamp(Path transcript) {
        try {
            return SessionEditHistoryService.stamp(transcript);
        } catch (IOException | UncheckedIOException e) {
            throw new IllegalArgumentException("The session history could not be read", e);
        }
    }

    /** The submitted operations must be exactly the latest recorded edits of the file. */
    private void verifyTarget(Target target, List<JsonObject> records) {
        String file = identity(Path.of(target.path()));
        List<JsonObject> applied = new ArrayList<>();
        for (JsonObject record : records) {
            if (SessionEditHistoryService.isFailed(record) || isDryRun(record) || !this.touches(record, file)) {
                continue;
            }
            require(record.has("result"), "An edit of this file has not finished");
            applied.add(record);
        }
        applied.sort(Comparator.comparingLong(SessionDiscardGuard::effectTime));
        requireUnambiguousOrder(applied);

        require(target.operations() != null && !target.operations().isEmpty(), "No operations to undo");
        List<JsonObject> operations = target.operations().asList().stream().map(JsonElement::getAsJsonObject).toList();
        operations.forEach(SessionDiscardGuard::requirePlainShape);
        Set<String> submitted = new LinkedHashSet<>();
        operations.forEach(operation -> submitted.add(toolUseId(operation)));
        require(submitted.size() <= applied.size(), "The history does not contain these edits");
        List<JsonObject> latest = applied.subList(applied.size() - submitted.size(), applied.size());
        require(List.copyOf(submitted).equals(latest.stream().map(record -> text(record, "toolUseId")).toList()),
                "These are not the latest edits of this file");

        int next = 0;
        for (JsonObject record : latest) {
            require(!record.get("rewound").getAsBoolean(), "An edit of this file was rewound");
            require(SessionEditHistoryService.recordedPaths(record).size() == 1,
                    "An edit changed several files at once");
            String id = text(record, "toolUseId");
            int first = next;
            while (next < operations.size() && id.equals(toolUseId(operations.get(next)))) {
                next++;
            }
            List<JsonObject> own = operations.subList(first, next);
            if (own.stream().anyMatch(operation -> "add".equals(text(operation, "fileChangeKind")))) {
                require(record == applied.get(0) && own.size() == 1, "The file existed before this session");
                verifyCreation(record, own.get(0));
            } else {
                verifyReplacements(record, own);
            }
        }
        require(next == operations.size(), "The operations are out of order");
        // Only a recorded creation may end in deleting the file.
        require(!"A".equals(target.status()) || "add".equals(text(operations.get(0), "fileChangeKind")),
                "The history does not show that this session created the file");
    }

    /**
     * The undo plan coerces value types and follows patches and moves, none of which are
     * verified here, so only the plain shape of a recorded text change may pass.
     */
    private static void requirePlainShape(JsonObject operation) {
        JsonElement kind = operation.get("fileChangeKind");
        boolean knownKind = isAbsent(kind)
                || isString(kind) && ("add".equals(kind.getAsString()) || "update".equals(kind.getAsString()));
        require(knownKind && isAbsent(operation.get("moveFrom")) && isAbsent(operation.get("patch"))
                        && isString(operation.get("oldString")) && isString(operation.get("newString")),
                "This kind of edit cannot be verified");
    }

    private static boolean isAbsent(JsonElement value) {
        return value == null || value.isJsonNull();
    }

    private static boolean isString(JsonElement value) {
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString();
    }

    private static void verifyCreation(JsonObject record, JsonObject operation) {
        JsonObject input = record.getAsJsonObject("input");
        require("write".equals(SessionEditHistoryService.normalizedName(record))
                        && resultText(record).startsWith("File created successfully at: " + text(input, "file_path"))
                        && normalized(operation, "oldString").isEmpty()
                        && normalized(operation, "newString").equals(normalized(input, "content")),
                "The history does not show that this session created the file");
    }

    private static void verifyReplacements(JsonObject record, List<JsonObject> operations) {
        List<List<String>> recorded = recordedReplacements(record.getAsJsonObject("input"));
        // Without the previous text, reversing could only blank what the file held before.
        require(recorded.stream().noneMatch(pair -> pair.get(0).isEmpty()),
                "The previous content was not recorded");
        List<List<String>> submitted = operations.stream()
                .map(operation -> List.of(normalized(operation, "oldString"), normalized(operation, "newString")))
                .toList();
        require(submitted.equals(recorded),
                "The submitted change differs from the recorded one");
    }

    private static List<List<String>> recordedReplacements(JsonObject input) {
        List<JsonObject> edits = new ArrayList<>();
        if (input.has("edits") && input.get("edits").isJsonArray()) {
            input.getAsJsonArray("edits").forEach(edit -> edits.add(edit.getAsJsonObject()));
        } else {
            edits.add(input);
        }
        return edits.stream()
                .map(edit -> List.of(firstText(edit, OLD_TEXT_KEYS), firstText(edit, NEW_TEXT_KEYS)))
                .filter(pair -> !pair.get(0).isEmpty() || !pair.get(1).isEmpty())
                .toList();
    }

    private boolean touches(JsonObject record, String file) {
        String base = this.history.recordedBase(record);
        try {
            return SessionEditHistoryService.recordedPaths(record).stream()
                    .anyMatch(path -> identity(FileAccessPolicy.resolve(path, base)).equals(file));
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("The history names a path that cannot be checked", e);
        }
    }

    /** Equal for every spelling of one file, including different letter case on Windows. */
    private static String identity(Path path) {
        try {
            Path real = Files.exists(path) ? path.toRealPath() : path.normalize();
            return real.getFileSystem().getSeparator().equals("\\")
                    ? real.toString().toLowerCase(java.util.Locale.ROOT) : real.toString();
        } catch (IOException e) {
            throw new IllegalArgumentException("A file of this session cannot be checked", e);
        }
    }

    private static void requireUnambiguousOrder(List<JsonObject> records) {
        for (int i = 0; i < records.size(); i++) {
            for (int j = i + 1; j < records.size(); j++) {
                JsonObject left = records.get(i);
                JsonObject right = records.get(j);
                if (Objects.equals(text(left, "agentId"), text(right, "agentId"))) {
                    continue;
                }
                require(isTimed(left) && isTimed(right)
                                && (left.get("start").getAsLong() > right.get("end").getAsLong()
                                || right.get("start").getAsLong() > left.get("end").getAsLong()),
                        "Agents edited this file at the same time");
            }
        }
    }

    private static boolean isTimed(JsonObject record) {
        return text(record, "start") != null && text(record, "end") != null;
    }

    private static long effectTime(JsonObject record) {
        String time = text(record, "end") != null ? text(record, "end") : text(record, "start");
        return time == null ? Long.MAX_VALUE : Long.parseLong(time);
    }

    private static boolean isDryRun(JsonObject record) {
        JsonObject input = record.getAsJsonObject("input");
        if (input.has("arguments") && input.get("arguments").isJsonObject()) {
            input = input.getAsJsonObject("arguments");
        }
        return "true".equals(text(input, "dryRun"));
    }

    /** The webview keys each operation by [source, tool call, path]. */
    private static String toolUseId(JsonObject operation) {
        try {
            return JsonParser.parseString(Objects.requireNonNull(text(operation, "ledgerKey")))
                    .getAsJsonArray().get(1).getAsString();
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("An operation cannot be matched to the history", e);
        }
    }

    private static String resultText(JsonObject record) {
        JsonElement content = record.getAsJsonObject("result").get("content");
        if (content == null || content.isJsonNull()) {
            return "";
        }
        if (content.isJsonPrimitive()) {
            return content.getAsString();
        }
        StringBuilder joined = new StringBuilder();
        content.getAsJsonArray().forEach(block -> {
            String part = block.isJsonObject() ? text(block.getAsJsonObject(), "text") : null;
            joined.append(part == null ? "" : part);
        });
        return joined.toString();
    }

    private static String firstText(JsonObject object, List<String> keys) {
        return keys.stream().map(key -> text(object, key)).filter(Objects::nonNull)
                .findFirst().map(LineSeparatorUtil::normalizeToLF).orElse("");
    }

    private static String normalized(JsonObject object, String key) {
        return firstText(object, List.of(key));
    }

    private static String text(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : null;
    }

    private static void require(boolean condition, String refusal) {
        if (!condition) {
            throw new IllegalArgumentException(refusal);
        }
    }
}
