package com.gatar.recipedealer.diagnostics;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import com.gatar.recipedealer.common.Hashing;

/**
 * Groups crash reports: the same crash of one build gets the same fingerprint. Frames are "class.method" without
 * file and line (an edit elsewhere in the method moves lines); the stack is obfuscated by R8, so groups are counted
 * per build type and version code as well.
 * <ul>
 * <li>{@code crash}: the class of the deepest cause and its first {@value #FRAMES} frames;</li>
 * <li>{@code anr}: the first {@value #FRAMES} Java frames of the main thread in the dump;</li>
 * <li>other kinds (or no frames): the kind and the exit description with numbers removed.</li>
 * </ul>
 */
public final class CrashFingerprint {

    static final int FRAMES = 5;

    private CrashFingerprint() {
    }

    /** The fingerprint (SHA-256 hex) and the top frame shown in the dashboard (null without frames). */
    public record Result(String fingerprint, String topFrame, String exceptionClass) {
    }

    public static Result of(String kind, String exceptionClass, String stackTrace, String anrTrace,
                            String exitDescription) {
        List<String> frames = List.of();
        String exception = exceptionClass;
        if ("crash".equals(kind) && stackTrace != null) {
            Section deepest = deepestCause(stackTrace);
            frames = deepest.frames();
            if (exception == null) {
                exception = deepest.exceptionClass();
            }
        } else if ("anr".equals(kind) && anrTrace != null) {
            frames = mainThreadFrames(anrTrace);
        }
        StringBuilder key = new StringBuilder(kind).append('\n');
        if (frames.isEmpty()) {
            key.append(exception == null ? "" : exception).append('\n')
                    .append(exitDescription == null ? "" : exitDescription.replaceAll("\\d+", "#"));
        } else {
            key.append(exception == null ? "" : exception).append('\n').append(String.join("\n", frames));
        }
        String hex = Hashing.sha256Hex(key.toString().getBytes(StandardCharsets.UTF_8));
        return new Result(hex, frames.isEmpty() ? null : frames.getFirst(), exception);
    }

    private record Section(String exceptionClass, List<String> frames) {
    }

    /**
     * The last top-level "Caused by:" section of a printed stack trace, else the first exception. Indented
     * "Caused by:" lines belong to a "Suppressed:" block and are not the main chain.
     */
    static Section deepestCause(String stackTrace) {
        String[] lines = stackTrace.split("\\R");
        int start = 0;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].startsWith("Caused by:")) {
                start = i;
            }
        }
        String header = lines.length == 0 ? "" : lines[start].strip();
        if (header.startsWith("Caused by:")) {
            header = header.substring("Caused by:".length()).strip();
        }
        int colon = header.indexOf(':');
        String exceptionClass = header.isEmpty() ? null : colon < 0 ? header : header.substring(0, colon).strip();
        List<String> frames = new ArrayList<>();
        for (int i = start + 1; i < lines.length && frames.size() < FRAMES; i++) {
            String line = lines[i].strip();
            if (line.startsWith("at ")) {
                frames.add(frame(line));
            } else if (!line.startsWith("...") && !line.isEmpty()) {
                break;
            }
        }
        return new Section(exceptionClass, frames);
    }

    /** Java frames of the {@code "main"} thread block of an ANR dump. */
    static List<String> mainThreadFrames(String anrTrace) {
        List<String> frames = new ArrayList<>();
        boolean inMain = false;
        for (String raw : anrTrace.split("\\R")) {
            String line = raw.strip();
            if (!inMain) {
                inMain = line.startsWith("\"main\"");
                continue;
            }
            if (line.isEmpty() || line.startsWith("\"")) {
                break;
            }
            if (line.startsWith("at ")) {
                frames.add(frame(line));
                if (frames.size() == FRAMES) {
                    break;
                }
            }
        }
        return frames;
    }

    private static String frame(String line) {
        String frame = line.substring(3).strip();
        int paren = frame.indexOf('(');
        return paren < 0 ? frame : frame.substring(0, paren);
    }
}
