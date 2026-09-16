package com.example.bitcomputer.observability;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SafeThrowableTest {

    @Test
    void messageIsNeverIncluded() {
        IllegalStateException ex = new IllegalStateException("SECRET-123");

        String described = SafeThrowable.describe(ex);

        assertThat(described).doesNotContain("SECRET");
        assertThat(described).contains("java.lang.IllegalStateException");
        assertThat(described).contains("at " + ex.getStackTrace()[0]);
    }

    @Test
    void causeContributesOnlyItsTypeName() {
        java.sql.SQLException cause = new java.sql.SQLException("SECRET-CAUSE");
        RuntimeException ex = new RuntimeException("SECRET-OUTER", cause);

        String described = SafeThrowable.describe(ex);

        assertThat(described).doesNotContain("SECRET");
        assertThat(described).contains("java.lang.RuntimeException");
        assertThat(described).contains("caused by java.sql.SQLException");
    }

    @Test
    void withoutACauseThereIsNoCausedBySuffix() {
        IllegalArgumentException ex = new IllegalArgumentException("SECRET-NOCAUSE");

        assertThat(SafeThrowable.describe(ex)).doesNotContain("caused by");
    }

    @Test
    void nullThrowableDoesNotThrow() {
        assertThat(SafeThrowable.describe(null)).isEqualTo("null");
    }

    @Test
    void causeCycleDoesNotLoopForever() {
        RuntimeException a = new RuntimeException("SECRET-A");
        RuntimeException b = new RuntimeException("SECRET-B", a);
        a.initCause(b);

        String described = SafeThrowable.describe(a);

        assertThat(described).doesNotContain("SECRET");
        assertThat(described).contains("java.lang.RuntimeException");
        assertThat(described).contains("caused by java.lang.RuntimeException");
    }
}
