package com.gatar.recipedealer.diagnostics;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class CrashFingerprintTest {

    private static final String TRACE = """
            java.lang.RuntimeException: Unable to start activity: wrapped
            \tat android.app.ActivityThread.performLaunchActivity(ActivityThread.java:3782)
            \tat android.app.ActivityThread.handleLaunchActivity(ActivityThread.java:3922)
            Caused by: java.lang.IllegalStateException: url https://example.com/a
            \tat a.b.c(SourceFile:12)
            \tat a.b.d(SourceFile:40)
            \t... 12 more
            """;

    @Test
    void aCrashIsGroupedByItsDeepestCauseWithoutLinesOrMessages() {
        var first = CrashFingerprint.of("crash", null, TRACE, null, null);
        var moved = CrashFingerprint.of("crash", null,
                TRACE.replace("SourceFile:12", "SourceFile:99").replace("/a", "/b"), null, null);
        assertThat(first.fingerprint()).isEqualTo(moved.fingerprint());
        assertThat(first.topFrame()).isEqualTo("a.b.c");
        assertThat(first.exceptionClass()).isEqualTo("java.lang.IllegalStateException");

        var other = CrashFingerprint.of("crash", null, TRACE.replace("a.b.c(", "a.b.x("), null, null);
        assertThat(other.fingerprint()).isNotEqualTo(first.fingerprint());
    }

    @Test
    void aCauseInsideASuppressedBlockIsNotTheDeepestCause() {
        String withSuppressed = TRACE.replace("\t... 12 more\n", """
                \t... 12 more
                \tSuppressed: java.lang.Exception: from a coroutine
                \t\tat x.y.z(SourceFile:1)
                \tCaused by: java.io.IOException: inner
                \t\tat x.y.w(SourceFile:2)
                """);
        var result = CrashFingerprint.of("crash", null, withSuppressed, null, null);
        assertThat(result.exceptionClass()).isEqualTo("java.lang.IllegalStateException");
        assertThat(result.topFrame()).isEqualTo("a.b.c");
        assertThat(result.fingerprint()).isEqualTo(CrashFingerprint.of("crash", null, TRACE, null, null).fingerprint());
    }

    @Test
    void anAnrIsGroupedByTheMainThread() {
        String anr = """
                "Signal Catcher" daemon prio=10 tid=6 Runnable
                  at dalvik.system.VMStack.x(Native method)

                "main" prio=5 tid=1 Sleeping
                  | group="main" sCount=1
                  native: #00 pc 000a1b2c  /apex/com.android.runtime/lib64/bionic/libc.so (nanosleep+8)
                  at java.lang.Thread.sleep(Native method)
                  at com.gatar.recipedealer.ui.SettingsScreenKt.hang(SettingsScreen.kt:400)

                "Binder:1234_1" prio=5 tid=12 Native
                  at x.y.z(Native method)
                """;
        var result = CrashFingerprint.of("anr", null, null, anr, "user request after error: Input dispatching");
        assertThat(result.topFrame()).isEqualTo("java.lang.Thread.sleep");
        assertThat(CrashFingerprint.mainThreadFrames(anr))
                .containsExactly("java.lang.Thread.sleep", "com.gatar.recipedealer.ui.SettingsScreenKt.hang");
    }

    @Test
    void withoutFramesTheDescriptionWithoutNumbersGroups() {
        var a = CrashFingerprint.of("native_crash", null, null, null, "crash pid 1234 signal 11");
        var b = CrashFingerprint.of("native_crash", null, null, null, "crash pid 99 signal 11");
        assertThat(a.fingerprint()).isEqualTo(b.fingerprint());
        assertThat(a.topFrame()).isNull();
    }
}
