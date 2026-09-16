package com.example.bitcomputer.observability;

/**
 * 예외를 로그에 싣기 전에 메시지를 뺀 형태로 요약한다.
 *
 * <ul>
 *   <li>{@link Throwable#getMessage()} 는 어떤 경우에도 포함하지 않는다 - 식별자, 요청 값,
 *       외부 API 응답 본문 등이 그대로 실릴 수 있다.</li>
 *   <li>타입 FQCN 과 첫 스택 프레임(있으면)만 남긴다: "java.lang.IllegalStateException at
 *       com.example.Foo.bar(Foo.java:42)".</li>
 *   <li>cause 가 있으면 타입 이름만 체인으로 이어 붙인다("caused by ..."). cause 의 메시지는
 *       마찬가지로 넣지 않는다.</li>
 * </ul>
 */
public final class SafeThrowable {

    private SafeThrowable() {}

    public static String describe(Throwable t) {
        if (t == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder();
        appendTypeAndFrame(sb, t);

        // Throwable.getCause() 는 순환을 막아주지 않는다(initCause 는 자기 자신만 막는다) -
        // 방문한 인스턴스를 추적해 2개 이상으로 된 순환 cause 체인에서도 멈춘다.
        java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        seen.add(t);
        Throwable cause = t.getCause();
        while (cause != null && seen.add(cause)) {
            sb.append(", caused by ").append(cause.getClass().getName());
            cause = cause.getCause();
        }
        return sb.toString();
    }

    private static void appendTypeAndFrame(StringBuilder sb, Throwable t) {
        sb.append(t.getClass().getName());
        StackTraceElement[] trace = t.getStackTrace();
        if (trace != null && trace.length > 0) {
            sb.append(" at ").append(trace[0]);
        }
    }
}
